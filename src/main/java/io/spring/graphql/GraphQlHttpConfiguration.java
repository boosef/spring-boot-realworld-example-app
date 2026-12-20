package io.spring.graphql;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.graphql.server.WebGraphQlHandler;
import org.springframework.graphql.server.webmvc.GraphQlHttpHandler;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class GraphQlHttpConfiguration {

  // The REST API turns on UNWRAP_ROOT_VALUE for the shared JSON mapper; GraphQL request bodies
  // ({"query": ...}) have no root wrapper, so GraphQL gets a mapper of its own.
  @Bean
  public GraphQlHttpHandler graphQlHttpHandler(WebGraphQlHandler webGraphQlHandler) {
    return new GraphQlHttpHandler(
        webGraphQlHandler, new JacksonJsonHttpMessageConverter(JsonMapper.builder().build()));
  }
}
