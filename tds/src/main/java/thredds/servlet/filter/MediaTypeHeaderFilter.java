/*
 * Copyright (c) 2026 University Corporation for Atmospheric Research/Unidata
 * See LICENSE for license information.
 */

package thredds.servlet.filter;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.util.MimeTypeUtils;

/**
 * Temporarily repairs {@code Accept} and {@code Content-Type} headers that Spring Framework 7.1 rejects but 7.0
 * accepted, and logs every repair.
 * <p>
 * Spring Framework 7.1 rejects a media type with a parameter given more than once ({@code text/html;q=0.9;q=0.8}) or a
 * parameter with no value ({@code text/plain;charset}). Spring 7.0 accepted both: the last value of a repeated
 * parameter won, and a parameter with no value was ignored. Without this filter, such an {@code Accept} header gets
 * {@code 406 Not Acceptable} from any handler whose response type Spring negotiates.
 * <p>
 * This is temporary. It gives NSF Unidata time to find and fix such clients, and will be
 * removed in an upcoming release, after which these requests will be rejected.
 */
public class MediaTypeHeaderFilter implements Filter {
  /** The logger that records each repaired header, written to invalidMediaTypeHeader.log by the TDS log4j2.xml. */
  public static final String LOGGER_NAME = "thredds.http.invalidMediaType";

  /** The longest client-supplied value written to the log; longer values are cut. */
  static final int MAX_LOGGED_LENGTH = 512;

  private static final Logger repairLog = LoggerFactory.getLogger(LOGGER_NAME);

  @Override
  public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
      throws IOException, ServletException {
    if (!(servletRequest instanceof HttpServletRequest)) {
      chain.doFilter(servletRequest, servletResponse);
      return;
    }
    HttpServletRequest request = (HttpServletRequest) servletRequest;

    List<String> acceptValues = headerValues(request, HttpHeaders.ACCEPT);
    List<String> repairedAccept = null;
    for (int i = 0; i < acceptValues.size(); i++) {
      Repair repair = repairMediaTypeList(acceptValues.get(i));
      if (repair != null) {
        if (repairedAccept == null) {
          repairedAccept = new ArrayList<>(acceptValues);
        }
        repairedAccept.set(i, repair.repaired);
        log(request, HttpHeaders.ACCEPT, repair);
      }
    }

    String contentType = request.getContentType();
    Repair contentTypeRepair = repairMediaType(contentType);
    if (contentTypeRepair != null) {
      log(request, HttpHeaders.CONTENT_TYPE, contentTypeRepair);
    }

    if (repairedAccept == null && contentTypeRepair == null) {
      chain.doFilter(request, servletResponse);
    } else {
      chain.doFilter(
          new RepairedRequest(request, repairedAccept, contentTypeRepair == null ? null : contentTypeRepair.repaired),
          servletResponse);
    }
  }

  /** A header value that Spring 7.1 rejects, why, and the value Spring 7.0 would have read. */
  static final class Repair {
    final String original;
    final String repaired;
    final String reason;

    Repair(String original, String repaired, String reason) {
      this.original = original;
      this.repaired = repaired;
      this.reason = reason;
    }
  }

  /**
   * Repair a comma-separated list of media types, such as an {@code Accept} header value.
   *
   * @return null if the value needs no repair, or if repairing it would not make it acceptable to Spring
   */
  static Repair repairMediaTypeList(String value) {
    String reason = rejection(value, true);
    if (reason == null) {
      return null;
    }
    List<String> elements = new ArrayList<>();
    for (String element : MimeTypeUtils.tokenize(value)) {
      if (!element.isBlank()) {
        elements.add(rejection(element, false) == null ? element.trim() : rewriteAsSpring70(element));
      }
    }
    String repaired = String.join(", ", elements);
    return rejection(repaired, true) == null ? new Repair(value, repaired, reason) : null;
  }

  /**
   * Repair a single media type, such as a {@code Content-Type} header value.
   *
   * @return null if the value needs no repair, or if repairing it would not make it acceptable to Spring
   */
  static Repair repairMediaType(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String reason = rejection(value, false);
    if (reason == null) {
      return null;
    }
    String repaired = rewriteAsSpring70(value);
    return rejection(repaired, false) == null ? new Repair(value, repaired, reason) : null;
  }

  /** @return why Spring's parser rejects the value, or null if it accepts it */
  private static String rejection(String value, boolean list) {
    try {
      if (list) {
        MediaType.parseMediaTypes(value);
      } else {
        MediaType.parseMediaType(value);
      }
      return null;
    } catch (InvalidMediaTypeException e) {
      return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
  }

  /**
   * Rewrite one media type the way Spring 7.0 read it: a parameter with no value is dropped, and for a parameter given
   * more than once (names compared case-insensitively) the last value is kept.
   */
  static String rewriteAsSpring70(String mediaType) {
    List<String> parts = splitParameters(mediaType);
    Map<String, String> parameters = new LinkedHashMap<>();
    for (String parameter : parts.subList(1, parts.size())) {
      String trimmed = parameter.trim();
      int eq = trimmed.indexOf('=');
      if (eq < 0) {
        continue; // no value (or an empty part from ";;"): Spring 7.0 ignored it
      }
      String name = trimmed.substring(0, eq).trim();
      parameters.put(name.toLowerCase(Locale.ROOT), name + "=" + trimmed.substring(eq + 1).trim());
    }
    StringBuilder sb = new StringBuilder(parts.get(0).trim());
    for (String parameter : parameters.values()) {
      sb.append(';').append(parameter);
    }
    return sb.toString();
  }

  /** Split a media type on ';', except inside a quoted string, where '\' escapes the next character. */
  static List<String> splitParameters(String mediaType) {
    List<String> parts = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < mediaType.length(); i++) {
      char c = mediaType.charAt(i);
      if (quoted && c == '\\' && i + 1 < mediaType.length()) {
        current.append(c).append(mediaType.charAt(++i));
        continue;
      }
      if (c == '"') {
        quoted = !quoted;
      } else if (c == ';' && !quoted) {
        parts.add(current.toString());
        current.setLength(0);
        continue;
      }
      current.append(c);
    }
    parts.add(current.toString());
    return parts;
  }

  private static List<String> headerValues(HttpServletRequest request, String name) {
    Enumeration<String> values = request.getHeaders(name);
    return values == null ? Collections.emptyList() : Collections.list(values);
  }

  private static void log(HttpServletRequest request, String header, Repair repair) {
    repairLog.info("repaired {} for {} {}: \"{}\" was read as \"{}\" ({}); User-Agent: \"{}\"", header,
        request.getMethod(), forLog(request.getRequestURI()), forLog(repair.original), forLog(repair.repaired),
        forLog(repair.reason), forLog(request.getHeader(HttpHeaders.USER_AGENT)));
  }

  /** Make a client-supplied value safe to log: escape control characters, quotes and '\', and cut long values. */
  static String forLog(String value) {
    if (value == null) {
      return "-";
    }
    boolean cut = value.length() > MAX_LOGGED_LENGTH;
    String s = cut ? value.substring(0, MAX_LOGGED_LENGTH) : value;
    StringBuilder sb = new StringBuilder(s.length() + 16);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\\') {
        sb.append('\\').append(c);
      } else if (c < 0x20 || c == 0x7f) {
        sb.append(String.format("\\u%04x", (int) c));
      } else {
        sb.append(c);
      }
    }
    if (cut) {
      sb.append("...[cut at ").append(MAX_LOGGED_LENGTH).append(" characters]");
    }
    return sb.toString();
  }

  /** The request as passed on: repaired Accept and Content-Type values, everything else unchanged. */
  static final class RepairedRequest extends HttpServletRequestWrapper {
    private final List<String> accept; // null: unchanged
    private final String contentType; // null: unchanged

    RepairedRequest(HttpServletRequest request, List<String> accept, String contentType) {
      super(request);
      this.accept = accept;
      this.contentType = contentType;
    }

    @Override
    public String getHeader(String name) {
      if (accept != null && HttpHeaders.ACCEPT.equalsIgnoreCase(name)) {
        return accept.isEmpty() ? null : accept.get(0);
      }
      if (contentType != null && HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
        return contentType;
      }
      return super.getHeader(name);
    }

    @Override
    public Enumeration<String> getHeaders(String name) {
      if (accept != null && HttpHeaders.ACCEPT.equalsIgnoreCase(name)) {
        return Collections.enumeration(accept);
      }
      if (contentType != null && HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
        return Collections.enumeration(List.of(contentType));
      }
      return super.getHeaders(name);
    }

    @Override
    public String getContentType() {
      return contentType != null ? contentType : super.getContentType();
    }
  }
}
