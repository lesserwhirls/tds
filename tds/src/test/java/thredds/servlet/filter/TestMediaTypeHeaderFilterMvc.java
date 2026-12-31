/*
 * Copyright (c) 2026 University Corporation for Atmospheric Research/Unidata
 * See LICENSE for license information.
 */

package thredds.servlet.filter;

import static com.google.common.truth.Truth.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import thredds.mock.web.MockTdsContextLoader;

/**
 * {@link MediaTypeHeaderFilter} as wired in applicationContext.xml.
 * <p>
 * The "without the filter" tests record what Spring Framework 7.1 does with these headers in the TDS. If one of them
 * starts failing after a Spring upgrade, Spring's behavior has changed again: check whether the filter is still needed.
 */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(locations = {"/WEB-INF/applicationContext.xml", "/WEB-INF/spring-servlet.xml"},
    loader = MockTdsContextLoader.class)
public class TestMediaTypeHeaderFilterMvc {
  // A @ResponseBody handler returning an object: Spring chooses the response type from the Accept header
  private static final String NEGOTIATED = "/radarServer/nexrad/level3/IDD/stations.xml";
  // A handler that reads a form post
  private static final String FORM_POST = "/ncss/grid/localContent/testGridAsPoint.nc/dataset.xml";
  private static final String BAD_ACCEPT = "text/html;q=0.9;q=0.8, */*;q=0.1";
  private static final String BAD_CONTENT_TYPE = "application/x-www-form-urlencoded;charset";

  @Autowired
  private WebApplicationContext wac;

  // Logback reads an event's MDC lazily, but RequestBracketingLogMessageFilter clears the MDC when the request ends,
  // so capture it when the event is logged
  private final ListAppender<ILoggingEvent> events = new ListAppender<>() {
    @Override
    protected void append(ILoggingEvent event) {
      event.prepareForDeferredProcessing();
      super.append(event);
    }
  };
  private final Logger repairLogger = (Logger) LoggerFactory.getLogger(MediaTypeHeaderFilter.LOGGER_NAME);
  private Level repairLevel;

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

  private MockMvc withoutFilters() {
    return MockMvcBuilders.webAppContextSetup(wac).build();
  }

  // The servlet filters as configured in applicationContext.xml
  private MockMvc withFilters() {
    return MockMvcBuilders.webAppContextSetup(wac).addFilter(wac.getBean("springDelegatingFilter", Filter.class))
        .build();
  }

  private static MockHttpServletResponse perform(MockMvc mockMvc, MockHttpServletRequestBuilder builder, String path)
      throws Exception {
    // The spring servlet is mapped to "/", so the container puts the whole path in servletPath.
    return mockMvc.perform(builder.with(request -> {
      request.setServletPath(path);
      request.setPathInfo(null);
      return request;
    })).andReturn().getResponse();
  }

  // One path for each of the five filter chains in applicationContext.xml
  // The handler's answer doesn't matter here
  @ParameterizedTest
  @ValueSource(strings = {"/dap4/nosuch/x.nc.dmr.xml", "/dodsC/nosuch/x.nc.dds", "/wms/nosuch/x.nc",
      "/fileServer/nosuch/x.nc", "/catalog/catalog.xml"})
  public void filterRunsInEveryFilterChainAfterTheRequestIdIsSet(String path) throws Exception {
    perform(withFilters(), get(path).header("Accept", BAD_ACCEPT), path);
    assertThat(events.list).hasSize(1);
    assertThat(events.list.get(0).getFormattedMessage()).startsWith("repaired Accept for GET " + path + ": ");
    // set by RequestBracketingLogMessageFilter, so the line can be matched to threddsServlet.log
    assertThat(events.list.get(0).getMDCPropertyMap()).containsKey("ID");
  }

  @Test
  public void badAcceptIsRejectedWithoutTheFilter() throws Exception {
    assertThat(perform(withoutFilters(), get(NEGOTIATED).header("Accept", BAD_ACCEPT), NEGOTIATED).getStatus())
        .isEqualTo(406);
  }

  @Test
  public void badAcceptIsAnsweredWithTheFilter() throws Exception {
    MockHttpServletResponse good = perform(withFilters(), get(NEGOTIATED).header("Accept", "*/*;q=0.1"), NEGOTIATED);
    assertThat(good.getStatus()).isEqualTo(200);
    assertThat(events.list).isEmpty();

    MockHttpServletResponse bad = perform(withFilters(), get(NEGOTIATED).header("Accept", BAD_ACCEPT), NEGOTIATED);
    assertThat(bad.getStatus()).isEqualTo(200);
    assertThat(bad.getContentAsString()).isEqualTo(good.getContentAsString());

    assertThat(events.list).hasSize(1);
    ILoggingEvent event = events.list.get(0);
    assertThat(event.getFormattedMessage()).startsWith("repaired Accept for GET " + NEGOTIATED + ": ");
    // the request ID set by RequestBracketingLogMessageFilter, so the line can be matched to threddsServlet.log
    assertThat(event.getMDCPropertyMap()).containsKey("ID");
  }

  // No TDS handler makes Spring parse Content-Type (no @RequestBody, HttpEntity argument or "consumes"), so Spring 7.1
  // does not reject a bad one here. The filter still repairs and logs it, to find the clients that send one.
  @Test
  public void badContentTypeIsNotRejectedEvenWithoutTheFilter() throws Exception {
    assertThat(
        perform(withoutFilters(), post(FORM_POST).contentType(BAD_CONTENT_TYPE).content("a=b"), FORM_POST).getStatus())
        .isEqualTo(200);
  }

  @Test
  public void badContentTypeIsRepairedAndLoggedWithTheFilter() throws Exception {
    assertThat(
        perform(withFilters(), post(FORM_POST).contentType(BAD_CONTENT_TYPE).content("a=b"), FORM_POST).getStatus())
        .isEqualTo(200);
    assertThat(events.list).hasSize(1);
    assertThat(events.list.get(0).getFormattedMessage()).startsWith("repaired Content-Type for POST " + FORM_POST
        + ": \"" + BAD_CONTENT_TYPE + "\" was read as " + "\"application/x-www-form-urlencoded\"");
  }
}
