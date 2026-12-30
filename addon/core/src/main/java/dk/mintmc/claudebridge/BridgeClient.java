package dk.mintmc.claudebridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.concurrent.LinkedBlockingQueue;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import net.labymod.api.Laby;

/**
 * Ringer ud til bridgen over TLS og holder forbindelsen i live. Certifikatet er selvsigneret, så det genkendes på sit
 * fingeraftryk, der ligger i jar'en. Beskeder er JSON, én pr. linje.
 */
class BridgeClient {

  private static final int CONNECT_TIMEOUT = 10_000;
  /** Bridgen pinger hvert 20. sekund. */
  private static final int READ_TIMEOUT = 60_000;
  private static final int MAX_QUEUED = 1_000;

  private final ClaudeBridgeAddon addon;
  private final Commands commands;
  private final InputController input;
  private volatile LinkedBlockingQueue<String> outgoing;
  private volatile SSLSocket socket;

  BridgeClient(ClaudeBridgeAddon addon, Commands commands, InputController input) {
    this.addon = addon;
    this.commands = commands;
    this.input = input;
  }

  void start() {
    JsonObject target;
    try (InputStream in = BridgeClient.class.getResourceAsStream("/assets/claudebridge/bridge.json")) {
      if (in == null) {
        this.addon.logger().error("bridge.json mangler i jar'en, så der kan ikke forbindes til Claude");
        return;
      }
      target = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
    } catch (IOException e) {
      this.addon.logger().error("Kunne ikke læse bridge.json", e);
      return;
    }
    this.addon.configuration().enabled().addChangeListener(enabled -> {
      if (!enabled) {
        this.close(this.socket);
      }
    });
    this.daemon("ClaudeBridge", () -> this.run(target));
  }

  /** Sendes kun, hvis der er forbindelse. */
  void sendEvent(JsonObject event) {
    this.send(event);
  }

  private void run(JsonObject target) {
    long wait = 2_000;
    while (true) {
      if (this.addon.configuration().enabled().get()) {
        long started = System.currentTimeMillis();
        try {
          this.session(target);
        } catch (Exception e) {
          this.addon.logger().debug("Claude-bridge: " + e);
        }
        this.outgoing = null;
        this.input.releaseAll();
        wait = System.currentTimeMillis() - started > 60_000 ? 2_000 : Math.min(wait * 2, 30_000);
      } else {
        wait = 2_000;
      }
      try {
        Thread.sleep(wait);
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  private void session(JsonObject target) throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, new TrustManager[]{new PinnedCertificate(target.get("fingerprint").getAsString())},
        new SecureRandom());
    try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
      socket.connect(new InetSocketAddress(target.get("host").getAsString(), target.get("port").getAsInt()),
          CONNECT_TIMEOUT);
      socket.setSoTimeout(READ_TIMEOUT);
      socket.startHandshake();
      this.socket = socket;

      LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>(MAX_QUEUED);
      JsonObject hello = new JsonObject();
      hello.addProperty("type", "hello");
      hello.addProperty("token", target.get("token").getAsString());
      hello.addProperty("addon", this.addon.addonInfo().getVersion());
      hello.addProperty("minecraft", Laby.labyAPI().minecraft().getVersion());
      hello.addProperty("player", Laby.labyAPI().getName());
      queue.add(hello.toString());
      this.outgoing = queue;
      Thread writer = this.daemon("ClaudeBridge-Writer", () -> this.write(socket, queue));
      try {
        BufferedReader reader = new BufferedReader(
            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
          this.handle(JsonParser.parseString(line).getAsJsonObject());
        }
      } finally {
        writer.interrupt();
      }
    }
  }

  private void handle(JsonObject message) {
    if (!message.has("id")) {
      JsonObject pong = new JsonObject();
      pong.addProperty("type", "pong");
      this.send(pong);
      return;
    }
    JsonObject reply = new JsonObject();
    reply.add("id", message.get("id"));
    JsonObject params = message.has("params") ? message.getAsJsonObject("params") : new JsonObject();
    this.commands.run(message.get("method").getAsString(), params).whenComplete((result, error) -> {
      if (error == null) {
        reply.add("result", result);
      } else {
        Throwable cause = error.getCause() != null ? error.getCause() : error;
        reply.addProperty("error", cause instanceof CommandException ? cause.getMessage() : cause.toString());
        if (!(cause instanceof CommandException)) {
          this.addon.logger().error("Fejl i Claude-kommando", cause);
        }
      }
      this.send(reply);
    });
  }

  private void send(JsonObject message) {
    LinkedBlockingQueue<String> queue = this.outgoing;
    if (queue != null && !queue.offer(message.toString())) {
      this.addon.logger().warn("Køen til Claude-bridgen er fuld, en besked blev droppet");
    }
  }

  private void write(SSLSocket socket, LinkedBlockingQueue<String> queue) {
    try {
      OutputStream out = socket.getOutputStream();
      while (true) {
        out.write((queue.take() + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
      }
    } catch (IOException | InterruptedException e) {
      this.close(socket);
    }
  }

  private void close(SSLSocket socket) {
    try {
      if (socket != null) {
        socket.close();
      }
    } catch (IOException ignored) {
      // Den er væk under alle omstændigheder
    }
  }

  private Thread daemon(String name, Runnable task) {
    Thread thread = new Thread(task, name);
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  private record PinnedCertificate(String fingerprint) implements X509TrustManager {

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      try {
        byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
        if (!MessageDigest.isEqual(actual, HexFormat.of().parseHex(this.fingerprint))) {
          throw new CertificateException("Bridgens certifikat er ikke det forventede");
        }
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new CertificateException(e);
      }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
      throw new CertificateException("Kun til klienter");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}
