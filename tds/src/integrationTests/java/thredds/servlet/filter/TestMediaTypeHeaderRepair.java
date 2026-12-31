/*
 * Copyright (c) 2026 University Corporation for Atmospheric Research/Unidata
 * See LICENSE for license information.
 */

package thredds.servlet.filter;

import static com.google.common.truth.Truth.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import thredds.test.util.TestOnLocalServer;

/**
 * Malformed Accept and Content-Type headers on a running TDS: answered as before, and logged to
 * invalidMediaTypeHeader.log (see {@link MediaTypeHeaderFilter}).
 */
public class TestMediaTypeHeaderRepair {
  // A @ResponseBody handler returning an object: without the filter, Spring 7.1 answers 406 to a malformed Accept
  private static final String NEGOTIATED = "radarServer/nexrad/level3/IDD/stations.xml";
  private static final String FORM_POST = "ncss/grid/localContent/testGridAsPoint.nc/dataset.xml";

  private final HttpClient client = HttpClient.newHttpClient();
  // Identifies this test's lines in the log
  private final String userAgent = "TestMediaTypeHeaderRepair/" + UUID.randomUUID();

  private HttpResponse<String> send(HttpRequest.Builder builder, String path) throws Exception {
    HttpRequest request =
        builder.uri(URI.create(TestOnLocalServer.withHttpPath(path))).header("User-Agent", userAgent).build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private List<String> loggedLines() throws IOException {
    Path log = Paths.get(System.getProperty("tds.content.root.path"), "thredds", "logs", "invalidMediaTypeHeader.log");
    assertThat(Files.exists(log)).isTrue();
    return Files.readAllLines(log, StandardCharsets.UTF_8).stream().filter(line -> line.contains(userAgent))
        .collect(Collectors.toList());
  }

  @Test
  public void malformedAcceptIsAnsweredAsBeforeAndLogged() throws Exception {
    HttpResponse<String> good =
        send(HttpRequest.newBuilder().GET().header("Accept", "text/html, */*;q=0.1"), NEGOTIATED);
    HttpResponse<String> bad =
        send(HttpRequest.newBuilder().GET().header("Accept", "text/html;q=0.9;q=0.8, */*;q=0.1"), NEGOTIATED);

    assertThat(good.statusCode()).isEqualTo(200);
    assertThat(bad.statusCode()).isEqualTo(200);
    assertThat(bad.body()).isEqualTo(good.body());

    List<String> lines = loggedLines();
    assertThat(lines).hasSize(1);
    assertThat(lines.get(0)).contains("repaired Accept for GET /thredds/" + NEGOTIATED + ": "
        + "\"text/html;q=0.9;q=0.8, */*;q=0.1\" was read as \"text/html;q=0.8, */*;q=0.1\"");
    assertThat(lines.get(0)).doesNotContain("127.0.0.1");
  }

  @Test
  public void malformedContentTypeIsAnsweredAsBeforeAndLogged() throws Exception {
    String body = "accept=xml";
    HttpResponse<String> good = send(HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8"), FORM_POST);
    HttpResponse<String> bad = send(HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8;charset=UTF-8"), FORM_POST);

    assertThat(good.statusCode()).isEqualTo(200);
    assertThat(bad.statusCode()).isEqualTo(200);
    assertThat(bad.body()).isEqualTo(good.body());

    List<String> lines = loggedLines();
    assertThat(lines).hasSize(1);
    assertThat(lines.get(0)).contains("repaired Content-Type for POST /thredds/" + FORM_POST + ": "
        + "\"application/x-www-form-urlencoded;charset=UTF-8;charset=UTF-8\" was read as "
        + "\"application/x-www-form-urlencoded;charset=UTF-8\"");
  }
}
