package io.spring.api.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.context.request.ServletWebRequest;

public class CustomizeExceptionHandlerTest {

  @Test
  public void should_list_allowed_methods_in_a_fixed_order() throws Exception {
    ResponseEntity<Object> response =
        new CustomizeExceptionHandler()
            .handleException(
                new HttpRequestMethodNotSupportedException("PATCH", Arrays.asList("POST", "GET")),
                new ServletWebRequest(new MockHttpServletRequest(), new MockHttpServletResponse()));

    assertEquals(
        Arrays.asList(HttpMethod.GET, HttpMethod.POST),
        new ArrayList<>(response.getHeaders().getAllow()));
  }
}
