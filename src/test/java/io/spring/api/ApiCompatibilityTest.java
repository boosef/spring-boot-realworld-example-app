package io.spring.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.io.IOException;
import java.io.UncheckedIOException;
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
