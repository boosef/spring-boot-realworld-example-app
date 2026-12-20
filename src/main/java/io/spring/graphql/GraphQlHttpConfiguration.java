package io.spring.graphql;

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
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;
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

  @Bean
  public GraphQlHttpHandler graphQlHttpHandler(WebGraphQlHandler webGraphQlHandler) {
    return new GraphQlHttpHandler(webGraphQlHandler, new JacksonJsonHttpMessageConverter(JSON));
  }

  // Spring for GraphQL answers 415 unless the request is application/json. DGS 4.9 read any POST:
  // a Content-Type containing "application/graphql" meant the body is the query itself, anything
  // else (such as text/plain from a browser fetch without headers) was parsed as JSON, and a body
  // it could not parse got 400 with an "Invalid query - ..." message. This route, ahead of Spring
  // Boot's, does the same and hands the request on as JSON. Multipart requests are left to Boot.
  @Bean
  @Order(Ordered.HIGHEST_PRECEDENCE)
  public RouterFunction<ServerResponse> dgsCompatibleGraphQlRoute(
      GraphQlHttpHandler graphQlHttpHandler, GraphQlProperties properties) {
    return RouterFunctions.route(
        RequestPredicates.POST(properties.getHttp().getPath())
            .and(request -> !isMultipart(request)),
        request -> handle(request, graphQlHttpHandler));
  }

  private static boolean isMultipart(ServerRequest request) {
    return request
        .headers()
        .contentType()
        .map(MediaType.MULTIPART_FORM_DATA::isCompatibleWith)
        .orElse(false);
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
    if (body == null || body.isEmpty()) {
      return invalid("Invalid GraphQL request - no request body was provided");
    }
    String contentType = request.headers().firstHeader(HttpHeaders.CONTENT_TYPE);
    String json;
    if (contentType != null && contentType.contains("application/graphql")) {
      json = JSON.writeValueAsString(Map.of("query", body));
    } else {
      try {
        JSON.readValue(body, REQUEST);
      } catch (MismatchedInputException e) {
        return invalid("Invalid query - No content to map to input.");
      } catch (JacksonException e) {
        return invalid("Invalid query - " + e.getMessage() + ".");
      }
      json = body;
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

  private static ServerResponse invalid(String message) {
    return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON).body(message);
  }
}
