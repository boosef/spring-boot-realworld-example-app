package io.spring.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the whole app on a real port and checks the HTTP behaviour that Spring Boot 4 changed by
 * default and the app keeps as it was.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class ApiCompatibilityTest {
  private static final Path DB;

  static {
    try {
      DB = Files.createTempFile("realworld-api-test", ".db");
      DB.toFile().deleteOnExit();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DB);
  }

  @LocalServerPort private int port;

  @Test
  public void should_return_spring_boot_error_body_for_unknown_article() {
    api()
        .get("/articles/no-such-article")
        .then()
        .statusCode(404)
        .contentType(ContentType.JSON)
        .body("status", equalTo(404))
        .body("error", equalTo("Not Found"))
        .body("path", equalTo("/articles/no-such-article"));
  }

  @Test
  public void should_forbid_updating_another_users_article() {
    String author = register("forbidden-author");
    String other = register("forbidden-other");
    String slug = createArticle(author, "Forbidden article");

    api()
        .header("Authorization", "Token " + other)
        .body(Map.of("article", Map.of("body", "changed")))
        .put("/articles/{slug}", slug)
        .then()
        .statusCode(403)
        .body("status", equalTo(403))
        .body("error", equalTo("Forbidden"));
  }

  @Test
  public void should_return_empty_body_for_malformed_json() {
    api()
        .body("{\"user\": {\"username\": ")
        .post("/users")
        .then()
        .statusCode(400)
        .body(emptyString());
  }

  @Test
  public void should_return_empty_body_and_allow_header_for_wrong_method() {
    String token = register("wrong-method");

    api()
        .header("Authorization", "Token " + token)
        .patch("/articles")
        .then()
        .statusCode(405)
        .header("Allow", equalTo("GET,POST"))
        .body(emptyString());
  }

  @Test
  public void should_return_spring_boot_error_body_for_unknown_path() {
    String token = register("unknown-path");

    api()
        .header("Authorization", "Token " + token)
        .get("/no-such-path")
        .then()
        .statusCode(404)
        .contentType(ContentType.JSON)
        .body("status", equalTo(404))
        .body("error", equalTo("Not Found"))
        .body("path", equalTo("/no-such-path"));
  }

  @Test
  public void should_accept_graphql_requests_without_root_wrapper() {
    api()
        .body(Map.of("query", "query { tags }"))
        .post("/graphql")
        .then()
        .statusCode(200)
        .body("errors", nullValue())
        .body("data.tags", notNullValue());
  }

  @Test
  public void should_answer_paths_with_a_trailing_slash() {
    String token = register("trailing-slash");
    String slug = createArticle(token, "Trailing slash");

    api().get("/articles/{slug}/", slug).then().statusCode(200).body("article.slug", equalTo(slug));
    api().get("/articles/").then().statusCode(200).body("articlesCount", notNullValue());
    api()
        .header("Authorization", "Token " + token)
        .get("/tags/")
        .then()
        .statusCode(200)
        .body("tags", notNullValue());
    api()
        .header("Authorization", "Token " + token)
        .body(Map.of("user", Map.of("bio", "with a slash")))
        .put("/user/")
        .then()
        .statusCode(200)
        .body("user.bio", equalTo("with a slash"));
  }

  @Test
  public void should_apply_security_rules_to_the_path_as_sent() {
    String author = register("slash-author");
    String other = register("slash-other");
    String slug = createArticle(author, "Slash security");

    api().get("/tags/").then().statusCode(401);
    api().get("/user/").then().statusCode(401);
    api()
        .header("Authorization", "Token " + other)
        .body(Map.of("article", Map.of("body", "changed")))
        .put("/articles/{slug}/", slug)
        .then()
        .statusCode(403)
        .body("path", equalTo("/articles/" + slug + "/"));
  }

  @Test
  public void should_accept_graphql_requests_that_are_not_application_json() {
    given()
        .port(port)
        .contentType("text/plain;charset=UTF-8")
        .body("{\"query\": \"{ tags }\"}")
        .post("/graphql")
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("data.tags", notNullValue());
    given()
        .port(port)
        .contentType("application/graphql")
        .body("{ tags }".getBytes(StandardCharsets.UTF_8))
        .post("/graphql")
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("data.tags", notNullValue());
  }

  @Test
  public void should_reject_unreadable_graphql_requests_with_a_message() {
    assertEquals(
        "Invalid query - No content to map to input.",
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .body("[{\"query\": \"{ tags }\"}]")
            .post("/graphql")
            .then()
            .statusCode(400)
            .contentType(ContentType.JSON)
            .extract()
            .asString());
    assertTrue(
        given()
            .port(port)
            .contentType("text/plain")
            .body("{ tags }")
            .post("/graphql")
            .then()
            .statusCode(400)
            .extract()
            .asString()
            .matches(
                "(?s)Invalid query - Unexpected character \\('t' \\(code 116\\)\\).*"
                    + "\\[Source: \\(String\\)\"\\{ tags }\"; line: 1, column: \\d+\\]\\."));
    assertEquals(
        "Invalid GraphQL request - no request body was provided",
        given()
            .port(port)
            .contentType("text/plain")
            .post("/graphql")
            .then()
            .statusCode(400)
            .extract()
            .asString());
    given()
        .port(port)
        .contentType(ContentType.JSON)
        .accept(ContentType.HTML)
        .body(Map.of("query", "{ tags }"))
        .post("/graphql")
        .then()
        .statusCode(406);
  }

  @Test
  public void should_accept_graphql_multipart_requests() {
    String token = register("multipart");

    multipart(
            "form-data",
            part("operations", "{\"query\": \"{ me { username } }\"}"),
            part("map", "{}"))
        .header("Authorization", "Token " + token)
        .post("/graphql")
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON)
        .body("data.me.username", equalTo("multipart"));
    multipart("mixed", part("operations", "{\"query\": \"{ tags }\"}"), part("map", "{}"))
        .post("/graphql")
        .then()
        .statusCode(200)
        .body("data.tags", notNullValue());
    String file = "Content-Disposition: form-data; name=\"0\"; filename=\"a.txt\"\r\n\r\nhello";
    String upload =
        "{\"query\": \"mutation($f: Upload) { x(f: $f) }\", \"variables\": {\"f\": null}}";
    multipart(
            "form-data",
            part("operations", upload),
            part("map", "{\"0\": [\"variables.f\"]}"),
            file)
        .post("/graphql")
        .then()
        .statusCode(200)
        .body(
            "errors[0].message", equalTo("Validation error (UnknownType) : Unknown type 'Upload'"));
    multipart("form-data", part("operations", upload), part("map", "{\"0\": [\"query\"]}"), file)
        .post("/graphql")
        .then()
        .statusCode(500);
    assertEquals(
        "Invalid GraphQL request - no request body was provided",
        multipart("form-data", part("query", "{ tags }"))
            .post("/graphql")
            .then()
            .statusCode(400)
            .extract()
            .asString());
    assertEquals(
        "Invalid GraphQL request - operationName must be a String",
        api()
            .body("{\"query\": \"{ tags }\", \"operationName\": 1}")
            .post("/graphql")
            .then()
            .statusCode(400)
            .extract()
            .asString());
  }

  @Test
  public void should_drop_null_tags_in_graphql_input_like_before() {
    String token = register("null-tags");

    api()
        .header("Authorization", "Token " + token)
        .body(
            Map.of(
                "query",
                "mutation { createArticle(input: {title: \"Null tags\", description: \"d\","
                    + " body: \"b\", tagList: [\"kept\", null]}) { article { tagList } } }"))
        .post("/graphql")
        .then()
        .statusCode(200)
        .body("errors", nullValue())
        .body("data.createArticle.article.tagList", equalTo(List.of("kept")));
  }

  @Test
  public void should_reject_files_for_typed_graphql_variables() {
    String token = register("file-variable");
    String file = "Content-Disposition: form-data; name=\"0\"; filename=\"a.txt\"\r\n\r\nhello";
    String create =
        "{\"query\": \"mutation($i: CreateArticleInput!) { createArticle(input: $i) { article {"
            + " title } } }\", \"variables\": {\"i\": {\"title\": \"File tag\", \"description\":"
            + " \"d\", \"body\": \"b\", \"tagList\": [null]}}}";

    String body =
        multipart(
                "form-data",
                part("operations", create),
                part("map", "{\"0\": [\"variables.i.tagList.0\"]}"),
                file)
            .header("Authorization", "Token " + token)
            .post("/graphql")
            .then()
            .statusCode(200)
            .contentType(ContentType.JSON)
            .body("data", nullValue())
            .body("errors[0].extensions.classification", equalTo("ValidationError"))
            .body(
                "errors[0].message",
                equalTo(
                    "Validation error (VariableTypeMismatch) : Variable 'i' of type"
                        + " 'CreateArticleInput!' cannot take an uploaded file"))
            .extract()
            .asString();
    assertTrue(!body.contains("SQL"), body);
    api().get("/articles/file-tag").then().statusCode(404);

    String unused =
        "{\"query\": \"query($t: String) { articles(first: 1, withTag: $t) { edges { node {"
            + " slug } } } }\", \"variables\": {\"t\": null, \"x\": null}}";
    multipart(
            "form-data",
            part("operations", unused),
            part("map", "{\"0\": [\"variables.x\"]}"),
            file)
        .post("/graphql")
        .then()
        .statusCode(200)
        .body("errors", nullValue())
        .body("data.articles.edges", notNullValue());
  }

  private static String part(String name, String value) {
    return "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value;
  }

  private RequestSpecification multipart(String subtype, String... parts) {
    StringBuilder body = new StringBuilder();
    for (String part : parts) {
      body.append("--boundary\r\n").append(part).append("\r\n");
    }
    body.append("--boundary--\r\n");
    return given()
        .port(port)
        .contentType("multipart/" + subtype + "; boundary=boundary")
        .body(body.toString().getBytes(StandardCharsets.UTF_8));
  }

  @Test
  public void should_keep_error_timestamp_format() {
    api()
        .get("/articles/no-such-article")
        .then()
        .statusCode(404)
        .body(
            "timestamp",
            matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+00:00"));
  }

  @Test
  public void should_ignore_content_after_the_json_body() {
    register("trailing-content");

    api()
        .body(
            "{\"user\": {\"email\": \"trailing-content@example.com\", \"password\": \"password\"}} x")
        .post("/users/login")
        .then()
        .statusCode(200)
        .body("user.username", equalTo("trailing-content"));
    api()
        .body("{\"query\": \"{ tags }\"} x")
        .post("/graphql")
        .then()
        .statusCode(200)
        .body("data.tags", notNullValue());
  }

  @Test
  public void should_keep_json_key_order() {
    String token = register("key-order");
    String slug = createArticle(token, "Key order");

    String user =
        api()
            .body(Map.of("user", Map.of("email", "key-order@example.com", "password", "password")))
            .post("/users/login")
            .then()
            .statusCode(200)
            .extract()
            .asString();
    assertEquals(Arrays.asList("email", "username", "bio", "image", "token"), keys(user, "/user"));

    String article = api().get("/articles/{slug}", slug).then().extract().asString();
    assertEquals(
        Arrays.asList(
            "id",
            "slug",
            "title",
            "description",
            "body",
            "favorited",
            "favoritesCount",
            "createdAt",
            "updatedAt",
            "tagList",
            "cursor",
            "author"),
        keys(article, "/article"));
    assertEquals(
        Arrays.asList("username", "bio", "image", "following"), keys(article, "/article/author"));

    String comment =
        api()
            .header("Authorization", "Token " + token)
            .body(Map.of("comment", Map.of("body", "a comment")))
            .post("/articles/{slug}/comments", slug)
            .then()
            .statusCode(201)
            .extract()
            .asString();
    assertEquals(
        Arrays.asList("id", "body", "createdAt", "updatedAt", "cursor", "author"),
        keys(comment, "/comment"));

    String profile = api().get("/profiles/key-order").then().extract().asString();
    assertEquals(Arrays.asList("username", "bio", "image", "following"), keys(profile, "/profile"));

    String articles = api().get("/articles").then().extract().asString();
    assertEquals(Arrays.asList("articles", "articlesCount"), keys(articles, ""));
  }

  private static List<String> keys(String json, String pointer) {
    return new ArrayList<>(JsonMapper.builder().build().readTree(json).at(pointer).propertyNames());
  }

  private RequestSpecification api() {
    return given().port(port).contentType(ContentType.JSON);
  }

  private String register(String username) {
    Map<String, Object> user = new HashMap<>();
    user.put("username", username);
    user.put("email", username + "@example.com");
    user.put("password", "password");
    return api()
        .body(Map.of("user", user))
        .post("/users")
        .then()
        .statusCode(201)
        .extract()
        .path("user.token");
  }

  private String createArticle(String token, String title) {
    Map<String, Object> article = new HashMap<>();
    article.put("title", title);
    article.put("description", "description");
    article.put("body", "body");
    article.put("tagList", Arrays.asList("java", "spring"));
    return api()
        .header("Authorization", "Token " + token)
        .body(Map.of("article", article))
        .post("/articles")
        .then()
        .statusCode(200)
        .extract()
        .path("article.slug");
  }
}
