package io.spring.graphql;

import graphql.language.AstPrinter;
import graphql.language.Document;
import graphql.language.OperationDefinition;
import graphql.language.VariableDefinition;
import graphql.parser.InvalidSyntaxException;
import graphql.parser.Parser;
import graphql.schema.idl.TypeUtil;
import graphql.validation.ValidationError;
import graphql.validation.ValidationErrorType;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.graphql.autoconfigure.GraphQlProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.graphql.server.WebGraphQlHandler;
import org.springframework.graphql.server.webmvc.GraphQlHttpHandler;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;
import org.springframework.web.util.WebUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class GraphQlHttpConfiguration {

  // The REST API turns on UNWRAP_ROOT_VALUE for the shared JSON mapper; GraphQL request bodies
  // ({"query": ...}) have no root wrapper, so GraphQL gets a mapper of its own. Like the mapper
  // DGS 4.9 used, it ignores content after the JSON object and quotes the input in parse errors.
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
          .build();

  private static final TypeReference<Map<String, Object>> REQUEST = new TypeReference<>() {};

  private static final TypeReference<Map<String, List<String>>> FILE_MAPPINGS =
      new TypeReference<>() {};

  @Bean
  public GraphQlHttpHandler graphQlHttpHandler(WebGraphQlHandler webGraphQlHandler) {
    return new GraphQlHttpHandler(webGraphQlHandler, new JacksonJsonHttpMessageConverter(JSON));
  }

  // Spring for GraphQL answers 415 unless the request is application/json. DGS 4.9 read any POST:
  // a Content-Type containing "application/graphql" meant the body is the query itself, anything
  // else (such as text/plain from a browser fetch without headers) was parsed as JSON, and a body
  // it could not parse got 400 with an "Invalid query - ..." message. Without a body (multipart
  // requests, whose stream the multipart parsing has consumed) it took the request as a GraphQL
  // multipart request from the "operations" and "map" parameters. This route, ahead of Spring
  // Boot's, does the same and hands the request on as JSON.
  @Bean
  @Order(Ordered.HIGHEST_PRECEDENCE)
  public RouterFunction<ServerResponse> dgsCompatibleGraphQlRoute(
      GraphQlHttpHandler graphQlHttpHandler, GraphQlProperties properties) {
    return RouterFunctions.route(
        RequestPredicates.POST(properties.getHttp().getPath()),
        request -> handle(request, graphQlHttpHandler));
  }

  private static ServerResponse handle(ServerRequest request, GraphQlHttpHandler handler)
      throws Exception {
    // DGS's endpoint only produced application/json.
    if (!request.headers().accept().isEmpty()
        && request.headers().accept().stream()
            .noneMatch(type -> type.isCompatibleWith(MediaType.APPLICATION_JSON))) {
      return ServerResponse.status(HttpStatus.NOT_ACCEPTABLE).build();
    }
    String body = request.body(String.class);
    String json;
    Map<String, Object> graphQlRequest;
    Set<String> fileVariables = Set.of();
    if (body != null && !body.isEmpty()) {
      String contentType = request.headers().firstHeader(HttpHeaders.CONTENT_TYPE);
      if (contentType != null && contentType.contains("application/graphql")) {
        graphQlRequest = Map.of("query", body);
        json = JSON.writeValueAsString(graphQlRequest);
      } else {
        try {
          graphQlRequest = JSON.readValue(body, REQUEST);
        } catch (MismatchedInputException e) {
          return invalid("Invalid query - No content to map to input.");
        } catch (JacksonException e) {
          return invalid("Invalid query - " + e.getMessage() + ".");
        }
        json = body;
      }
    } else {
      Optional<String> operations = request.param("operations");
      Optional<String> map = request.param("map");
      if (operations.isEmpty() || map.isEmpty()) {
        return invalid("Invalid GraphQL request - no request body was provided");
      }
      // Like DGS, unreadable "operations" or "map" values and bad file mappings fail with 500.
      graphQlRequest = JSON.readValue(operations.get(), REQUEST);
      fileVariables = checkFileMappings(request, graphQlRequest, map.get());
      json = operations.get();
    }
    Object operationName = graphQlRequest == null ? null : graphQlRequest.get("operationName");
    if (operationName != null && !(operationName instanceof String)) {
      return invalid("Invalid GraphQL request - operationName must be a String");
    }
    ValidationError fileError = fileOnTypedVariable(graphQlRequest, fileVariables);
    if (fileError != null) {
      return ServerResponse.ok()
          .contentType(MediaType.APPLICATION_JSON)
          .body(JSON.writeValueAsString(Map.of("errors", List.of(fileError.toSpecification()))));
    }
    // GraphQlHttpHandler reads the servlet request itself, so the JSON goes in a wrapper.
    HttpServletRequest servletRequest =
        new JsonRequest(request.servletRequest(), json.getBytes(StandardCharsets.UTF_8));
    return handler.handleRequest(ServerRequest.create(servletRequest, request.messageConverters()));
  }

  private static final class JsonRequest extends HttpServletRequestWrapper {
    private static final Map<String, String> HEADERS =
        Map.of(
            HttpHeaders.CONTENT_TYPE.toLowerCase(Locale.ROOT), MediaType.APPLICATION_JSON_VALUE,
            HttpHeaders.ACCEPT.toLowerCase(Locale.ROOT), MediaType.APPLICATION_JSON_VALUE);

    private final byte[] body;

    JsonRequest(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public String getContentType() {
      return MediaType.APPLICATION_JSON_VALUE;
    }

    @Override
    public String getCharacterEncoding() {
      return StandardCharsets.UTF_8.name();
    }

    @Override
    public int getContentLength() {
      return body.length;
    }

    @Override
    public long getContentLengthLong() {
      return body.length;
    }

    @Override
    public String getHeader(String name) {
      if (HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)) {
        return String.valueOf(body.length);
      }
      return HEADERS.getOrDefault(name.toLowerCase(Locale.ROOT), super.getHeader(name));
    }

    @Override
    public Enumeration<String> getHeaders(String name) {
      String value = getHeader(name);
      return value == null
          ? Collections.emptyEnumeration()
          : Collections.enumeration(List.of(value));
    }

    @Override
    public Enumeration<String> getHeaderNames() {
      Set<String> names = new LinkedHashSet<>(Collections.list(super.getHeaderNames()));
      names.add(HttpHeaders.CONTENT_TYPE);
      names.add(HttpHeaders.ACCEPT);
      return Collections.enumeration(names);
    }

    @Override
    public ServletInputStream getInputStream() {
      ByteArrayInputStream in = new ByteArrayInputStream(body);
      return new ServletInputStream() {
        @Override
        public int read() {
          return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
          return in.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
          return in.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException();
        }
      };
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }
  }

  // DGS put each uploaded file into the variables at the paths "map" names, rejecting paths that
  // do not lead to an empty spot in the variables. The schema has no Upload type, so no operation
  // can use a file; the paths are checked the same way and the variables are passed on as sent.
  // Returns the names of the variables that received a file.
  private static Set<String> checkFileMappings(
      ServerRequest request, Map<String, Object> graphQlRequest, String map) {
    Object variables = graphQlRequest.get("variables");
    Object extensions = graphQlRequest.get("extensions");
    if ((variables != null && !(variables instanceof Map))
        || (extensions != null && !(extensions instanceof Map))) {
      throw new IllegalStateException("variables and extensions must be objects");
    }
    Map<String, List<String>> fileMappings = JSON.readValue(map, FILE_MAPPINGS);
    MultipartHttpServletRequest multipart =
        WebUtils.getNativeRequest(request.servletRequest(), MultipartHttpServletRequest.class);
    Map<String, MultipartFile> files = multipart == null ? Map.of() : multipart.getFileMap();
    Object root = variables == null ? Map.of() : variables;
    Set<String> fileVariables = new LinkedHashSet<>();
    fileMappings.forEach(
        (name, paths) -> {
          MultipartFile file = files.get(name);
          if (file != null) {
            paths.forEach(path -> fileVariables.add(mapFile(path, root, file)));
          }
        });
    return fileVariables;
  }

  // DGS 4.9 handed the file object itself to the query, where a String variable got its Java
  // toString() text. Here a file sent for a variable the operation declares with a type other
  // than Upload is a validation error. Undeclared variables are ignored, as before, and Upload
  // variables fail validation because the schema has no such type.
  private static ValidationError fileOnTypedVariable(
      Map<String, Object> graphQlRequest, Set<String> fileVariables) {
    if (fileVariables.isEmpty() || !(graphQlRequest.get("query") instanceof String query)) {
      return null;
    }
    Document document;
    try {
      document = Parser.parse(query);
    } catch (InvalidSyntaxException e) {
      return null;
    }
    Object operationName = graphQlRequest.get("operationName");
    List<OperationDefinition> operations =
        document.getDefinitionsOfType(OperationDefinition.class).stream()
            .filter(operation -> operationName == null || operationName.equals(operation.getName()))
            .toList();
    if (operations.size() != 1) {
      return null;
    }
    for (VariableDefinition variable : operations.get(0).getVariableDefinitions()) {
      if (fileVariables.contains(variable.getName())
          && !"Upload".equals(TypeUtil.unwrapAll(variable.getType()).getName())) {
        return ValidationError.newValidationError()
            .validationErrorType(ValidationErrorType.VariableTypeMismatch)
            .sourceLocation(variable.getSourceLocation())
            .description(
                "Validation error (VariableTypeMismatch) : Variable '"
                    + variable.getName()
                    + "' of type '"
                    + AstPrinter.printAst(variable.getType())
                    + "' cannot take an uploaded file")
            .build();
      }
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static String mapFile(String path, Object variables, MultipartFile file) {
    String[] segments = path.split("\\.");
    if (segments.length < 2) {
      throw new IllegalStateException("object-path in map must have at least two segments");
    }
    if (!"variables".equals(segments[0])) {
      throw new IllegalStateException("can only map into variables");
    }
    Object location = variables;
    for (int i = 1; i < segments.length; i++) {
      String segment = segments[i];
      boolean last = i == segments.length - 1;
      Object previous;
      if (location instanceof Map) {
        Map<String, Object> object = (Map<String, Object>) location;
        previous = last ? object.put(segment, file) : object.get(segment);
      } else {
        List<Object> array = (List<Object>) location;
        int index = Integer.parseInt(segment);
        previous = last ? array.set(index, file) : array.get(index);
      }
      if (last && previous != null) {
        throw new IllegalStateException("expected null value when mapping " + path);
      }
      if (!last && previous == null) {
        throw new IllegalStateException("found null intermediate value when trying to map " + path);
      }
      location = previous;
    }
    return segments[1];
  }

  private static ServerResponse invalid(String message) {
    return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON).body(message);
  }
}
