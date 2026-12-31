/*
 * Copyright (c) 2026 University Corporation for Atmospheric Research/Unidata
 * See LICENSE for license information.
 */

package thredds.servlet.filter;

import static com.google.common.truth.Truth.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

public class TestMediaTypeHeaderFilter {
  private final ListAppender<ILoggingEvent> events = new ListAppender<>();
  private final Logger repairLogger = (Logger) LoggerFactory.getLogger(MediaTypeHeaderFilter.LOGGER_NAME);
  private Level repairLevel;

  // Capture INFO and above from the repair logger, without printing them to the console
  @BeforeEach
  public void attachAppender() {
    repairLevel = repairLogger.getLevel();
    events.start();
    repairLogger.setLevel(Level.INFO);
    repairLogger.setAdditive(false);
    repairLogger.addAppender(events);
  }

  @AfterEach
  public void detachAppender() {
    repairLogger.detachAppender(events);
    repairLogger.setLevel(repairLevel);
    repairLogger.setAdditive(true);
  }

  private List<String> logged() {
    return events.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.toList());
  }

  private static MockHttpServletRequest request() {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thredds/catalog/catalog.xml");
    request.setQueryString("secret=token");
    request.setRemoteAddr("192.0.2.17");
    request.addHeader("User-Agent", "probe/1.0");
    return request;
  }

  /** Run the filter and return the request that it passed on. */
  private static HttpServletRequest filter(HttpServletRequest request) throws Exception {
    MockFilterChain chain = new MockFilterChain();
    new MediaTypeHeaderFilter().doFilter(request, new MockHttpServletResponse(), chain);
    ServletRequest passedOn = chain.getRequest();
    assertThat(passedOn).isNotNull();
    return (HttpServletRequest) passedOn;
  }

  /////////////////////////////////////////////////////////////////////////////
  // Headers that need no repair

  @ParameterizedTest
  @ValueSource(strings = {"text/html, application/xhtml+xml, */*;q=0.8", "*/*", "application/json; charset=utf-8",
      "text/html;;q=0.5", "text/html;q=0.5;"})
  public void validAcceptIsPassedOnUntouched(String accept) throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", accept);
    assertThat(filter(request)).isSameInstanceAs(request);
    assertThat(logged()).isEmpty();
  }

  @Test
  public void requestWithoutTheHeadersIsPassedOnUntouched() throws Exception {
    MockHttpServletRequest request = request();
    assertThat(filter(request)).isSameInstanceAs(request);
    assertThat(logged()).isEmpty();
  }

  @Test
  public void validContentTypeIsPassedOnUntouched() throws Exception {
    MockHttpServletRequest request = request();
    request.setContentType("application/x-www-form-urlencoded; charset=UTF-8");
    assertThat(filter(request)).isSameInstanceAs(request);
    assertThat(logged()).isEmpty();
  }

  // Spring 7.0 rejected these too, so they are not softened, and are left for Spring to reject as before
  @ParameterizedTest
  @ValueSource(strings = {"text/html;q=abc", "text/html;q=2", "text", "text/", "text/plain;charset=",
      "text/html;q=0.9;q=0.8, text"})
  public void headerThatSpring70AlsoRejectedIsPassedOnUntouched(String value) throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", value);
    assertThat(filter(request)).isSameInstanceAs(request);
    assertThat(logged()).isEmpty();
  }

  /////////////////////////////////////////////////////////////////////////////
  // the rewrite matches what Spring 7.0.9 parsed these values as

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"text/html;q=0.9;q=0.8 | text/html;q=0.8", "text/plain;charset | text/plain",
      "application/x-www-form-urlencoded;charset=UTF-8;charset=ISO-8859-1 | application/x-www-form-urlencoded;charset=ISO-8859-1",
      "text/plain;CHARSET=utf-8;charset=utf-8 | text/plain;charset=utf-8",
      "text/plain;a=\"x;y\";a=\"z\" | text/plain;a=\"z\"", "text/plain;a=\"x;y\";b | text/plain;a=\"x;y\"",
      "text/html;level=1;level=2 | text/html;level=2", "*/*;charset | */*"})
  public void rewriteMatchesSpring70(String value, String expected) {
    MediaTypeHeaderFilter.Repair repair = MediaTypeHeaderFilter.repairMediaType(value);
    assertThat(repair).isNotNull();
    assertThat(repair.repaired).isEqualTo(expected);
    assertThat(MediaType.parseMediaType(repair.repaired)).isEqualTo(MediaType.parseMediaType(expected));
  }

  @Test
  public void quotedSemicolonDoesNotSplitAParameter() {
    assertThat(MediaTypeHeaderFilter.splitParameters("text/plain;a=\"x;y\";b=\"q\\\";r\""))
        .containsExactly("text/plain", "a=\"x;y\"", "b=\"q\\\";r\"").inOrder();
  }

  /////////////////////////////////////////////////////////////////////////////
  // Accept

  @Test
  public void acceptWithDuplicateParameterIsRepaired() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", "text/html;q=0.9;q=0.8, application/json");

    HttpServletRequest passedOn = filter(request);
    assertThat(passedOn).isNotSameInstanceAs(request);
    assertThat(passedOn.getHeader("Accept")).isEqualTo("text/html;q=0.8, application/json");
    assertThat(passedOn.getHeader("accept")).isEqualTo("text/html;q=0.8, application/json");
    assertThat(Collections.list(passedOn.getHeaders("ACCEPT"))).containsExactly("text/html;q=0.8, application/json");
    assertThat(MediaType.parseMediaTypes(passedOn.getHeader("Accept"))).hasSize(2);
    // other headers are untouched
    assertThat(passedOn.getHeader("User-Agent")).isEqualTo("probe/1.0");
    assertThat(Collections.list(passedOn.getHeaderNames())).contains("Accept");
  }

  @Test
  public void acceptWithValuelessParameterIsRepaired() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", "*/*;charset");
    assertThat(filter(request).getHeader("Accept")).isEqualTo("*/*");
  }

  @Test
  public void onlyTheBadAcceptLineIsRepaired() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", "application/json");
    request.addHeader("Accept", "text/html;q=0.9;q=0.8");

    HttpServletRequest passedOn = filter(request);
    assertThat(Collections.list(passedOn.getHeaders("Accept"))).containsExactly("application/json", "text/html;q=0.8")
        .inOrder();
    assertThat(passedOn.getHeader("Accept")).isEqualTo("application/json");
    assertThat(logged()).hasSize(1);
  }

  /////////////////////////////////////////////////////////////////////////////
  // Content-Type

  @Test
  public void contentTypeWithDuplicateParameterIsRepaired() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8;charset=UTF-8");

    HttpServletRequest passedOn = filter(request);
    assertThat(passedOn.getContentType()).isEqualTo("application/x-www-form-urlencoded;charset=UTF-8");
    assertThat(passedOn.getHeader("content-type")).isEqualTo("application/x-www-form-urlencoded;charset=UTF-8");
    assertThat(Collections.list(passedOn.getHeaders("Content-Type")))
        .containsExactly("application/x-www-form-urlencoded;charset=UTF-8");
  }

  @Test
  public void contentTypeWithValuelessParameterIsRepaired() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Content-Type", "text/plain;charset");
    assertThat(filter(request).getContentType()).isEqualTo("text/plain");
  }

  @Test
  public void bothHeadersAreRepairedAndLoggedSeparately() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", "*/*;charset");
    request.addHeader("Content-Type", "text/plain;charset");

    HttpServletRequest passedOn = filter(request);
    assertThat(passedOn.getHeader("Accept")).isEqualTo("*/*");
    assertThat(passedOn.getContentType()).isEqualTo("text/plain");
    assertThat(logged()).hasSize(2);
    assertThat(logged().get(0)).startsWith("repaired Accept for GET ");
    assertThat(logged().get(1)).startsWith("repaired Content-Type for GET ");
  }

  /////////////////////////////////////////////////////////////////////////////
  // logging

  @Test
  public void logLineRecordsTheRepairButNotTheClientAddressOrQuery() throws Exception {
    MockHttpServletRequest request = request();
    request.addHeader("Accept", "text/html;q=0.9;q=0.8");
    filter(request);

    assertThat(logged()).containsExactly("repaired Accept for GET /thredds/catalog/catalog.xml: "
        + "\"text/html;q=0.9;q=0.8\" was read as \"text/html;q=0.8\" (Invalid mime type \\\"text/html;q=0.9;q=0.8\\\": "
        + "duplicate parameter 'q=0.8'); User-Agent: \"probe/1.0\"");
    assertThat(logged().get(0)).doesNotContain("192.0.2.17");
    assertThat(logged().get(0)).doesNotContain("secret");
  }

  @Test
  public void everyRepairIsLogged() throws Exception {
    for (int i = 0; i < 3; i++) {
      MockHttpServletRequest request = request();
      request.addHeader("Accept", "text/html;q=0.9;q=0.8");
      filter(request);
    }
    assertThat(logged()).hasSize(3);
  }

  @Test
  public void missingUserAgentIsLoggedAsDash() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/thredds/wms/x.nc");
    request.addHeader("Accept", "*/*;charset");
    filter(request);
    assertThat(logged().get(0)).endsWith("User-Agent: \"-\"");
  }

  @Test
  public void clientValuesAreEscapedAndCut() {
    assertThat(MediaTypeHeaderFilter.forLog("a\u0001b\"c\\d\u007f")).isEqualTo("a\\u0001b\\\"c\\\\d\\u007f");
    assertThat(MediaTypeHeaderFilter.forLog(null)).isEqualTo("-");

    String cut = MediaTypeHeaderFilter.forLog("x".repeat(MediaTypeHeaderFilter.MAX_LOGGED_LENGTH + 10));
    assertThat(cut).startsWith("x".repeat(MediaTypeHeaderFilter.MAX_LOGGED_LENGTH) + "...[cut at ");
    assertThat(cut).doesNotContain("x".repeat(MediaTypeHeaderFilter.MAX_LOGGED_LENGTH + 1));
  }
}
