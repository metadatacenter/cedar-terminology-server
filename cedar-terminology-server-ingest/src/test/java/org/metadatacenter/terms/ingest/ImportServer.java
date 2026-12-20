package org.metadatacenter.terms.ingest;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A web server for import tests, bound to the loopback address on a port the system assigns. Each path serves the
 * document last given for it, a redirect, or a 404; every request is counted, so a test can prove a replay made none.
 */
final class ImportServer implements AutoCloseable {

  private record Response(int status, byte[] body, String contentType, String location) {}

  private final HttpServer server;
  private final Map<String, Response> responses = new ConcurrentHashMap<>();
  private final List<String> requested = new ArrayList<>();

  ImportServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      String path = exchange.getRequestURI().getPath();
      synchronized (requested) {
        requested.add(path);
      }
      Response r = responses.get(path);
      if (r == null) {
        exchange.sendResponseHeaders(404, -1);
      } else {
        if (r.location() != null) exchange.getResponseHeaders().add("Location", r.location());
        if (r.contentType() != null) exchange.getResponseHeaders().add("Content-Type", r.contentType());
        exchange.sendResponseHeaders(r.status(), r.body().length == 0 ? -1 : r.body().length);
        if (r.body().length > 0) {
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(r.body());
          }
        }
      }
      exchange.close();
    });
    server.start();
  }

  /** The URL of {@code path} on this server. */
  String url(String path) {
    return "http://" + server.getAddress().getAddress().getHostAddress() + ":" + server.getAddress().getPort() + "/"
        + path;
  }

  /** Serves {@code body} at {@code path} as Turtle. */
  void serve(String path, String body) {
    responses.put("/" + path, new Response(200, body.getBytes(StandardCharsets.UTF_8), "text/turtle", null));
  }

  /** Redirects {@code path} to {@code target}, a path on this server. */
  void redirect(String path, String target) {
    redirectTo(path, url(target));
  }

  /** Redirects {@code path} to {@code location}, any URL. */
  void redirectTo(String path, String location) {
    responses.put("/" + path, new Response(302, new byte[0], null, location));
  }

  /** Stops serving {@code path}, which then answers 404. */
  void remove(String path) {
    responses.remove("/" + path);
  }

  /** How many requests the server has answered. */
  int requests() {
    synchronized (requested) {
      return requested.size();
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
