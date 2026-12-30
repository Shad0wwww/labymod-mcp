package dk.mintmc.claudebridge;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.labymod.api.Laby;
import net.labymod.api.client.component.Component;
import net.labymod.api.client.network.server.ConnectableServerData;
import net.labymod.api.client.network.server.ServerAddress;
import net.labymod.api.client.network.server.ServerInfo;
import net.labymod.api.event.Phase;
import net.labymod.api.event.Subscribe;
import net.labymod.api.event.client.lifecycle.GameTickEvent;
import net.labymod.api.event.client.network.server.ServerDisconnectEvent;
import net.labymod.api.event.client.network.server.ServerJoinEvent;
import net.labymod.api.event.client.network.server.ServerKickEvent;
import net.labymod.api.event.client.network.server.SubServerSwitchEvent;
import net.labymod.api.notification.Notification;

/**
 * Forbinder igen, når serveren genstarter. Der er to forløb: man bliver smidt helt af og skal forbinde igen, eller
 * proxyen flytter en til en lobby, og så skal kommandoen (fx /server skygen) prøves, til man er tilbage.
 */
public class Reconnector {

  private static final long GIVE_UP_AFTER = 15 * 60_000;
  private static final long PING_INTERVAL = 3_000;
  private static final long JOIN_TIMEOUT = 30_000;
  private static final long MAX_BACKOFF = 20_000;
  private static final long COMMAND_DELAY = 3_000;
  private static final long COMMAND_INTERVAL = 8_000;
  private static final long COMMAND_GIVE_UP_AFTER = 5 * 60_000;

  /** Grunde, hvor det ikke hjælper at prøve igen, eller hvor man ville smide sig selv af et andet sted. */
  private static final List<String> FINAL_REASONS = List.of("banned", "bannet", "udelukket", "blacklist", "whitelist",
      "another location", "andet sted", "already connected", "invalid session", "failed to verify", "outdated",
      "not authenticated");

  enum State {
    IDLE, WAITING_FOR_RESTART, WAITING_FOR_SERVER, JOINING, SENDING_COMMAND
  }

  private final ClaudeBridgeAddon addon;
  private Consumer<JsonObject> events = event -> {
  };
  private State state = State.IDLE;
  private ConnectableServerData target;
  private String command = "";
  private String lastKick = "";
  private String note = "";
  private long deadline;
  private long nextAction;
  private int attempts;
  private boolean pinging;
  /** Skelner svar på gamle pings fra det igangværende forløb. */
  private int run;

  Reconnector(ClaudeBridgeAddon addon) {
    this.addon = addon;
  }

  void onEvent(Consumer<JsonObject> events) {
    this.events = events;
  }

  void join(String address) {
    this.leave();
    this.remember(address);
    this.begin(this.addon.configuration().rejoinCommand().get(), "forbinder til " + this.target.address());
  }

  /** Kaldes før genstarten. Reagerer på både at blive smidt af og at blive flyttet til en lobby. */
  void expectRestart(String command, long timeout) {
    if (!Laby.labyAPI().minecraft().isIngame() || !Laby.labyAPI().serverController().isConnected()) {
      if (this.state != State.IDLE) {
        // Er allerede på vej ind igen
        return;
      }
      throw new CommandException("Spilleren er ikke på en server, så der er intet at komme tilbage til");
    }
    this.requireTarget();
    this.command = command;
    this.run++;
    this.deadline = now() + timeout;
    this.set(State.WAITING_FOR_RESTART, "venter på, at serveren genstarter");
  }

  /** Forbinder nu. Er man stadig på, afbrydes der først. */
  void reconnectNow(String command) {
    this.requireTarget();
    this.leave();
    this.begin(command, "forbinder igen");
  }

  private void leave() {
    if (Laby.labyAPI().serverController().isConnected()) {
      this.set(State.IDLE, "");
      Laby.labyAPI().serverController().leaveServer();
    }
  }

  void cancel(String reason) {
    if (this.state != State.IDLE) {
      this.set(State.IDLE, reason);
    } else {
      this.note = reason;
    }
  }

  String configuredCommand() {
    return this.addon.configuration().rejoinCommand().get();
  }

  JsonObject describe() {
    JsonObject json = new JsonObject();
    json.addProperty("state", this.state.name().toLowerCase(Locale.ROOT));
    json.addProperty("note", this.note);
    json.addProperty("attempts", this.attempts);
    json.addProperty("auto_reconnect", this.addon.configuration().autoReconnect().get());
    json.addProperty("rejoin_command", this.configuredCommand());
    json.addProperty("last_kick", this.lastKick);
    json.addProperty("target", this.target == null ? "" : this.target.address().toString());
    return json;
  }

  @Subscribe
  public void onJoin(ServerJoinEvent event) {
    this.target = event.serverData().copy();
    this.emit("join", this.target.address().toString());
    if (this.state == State.JOINING || this.state == State.WAITING_FOR_SERVER) {
      this.joined();
    }
  }

  @Subscribe
  public void onSwitch(SubServerSwitchEvent event) {
    this.emit("server_switch", event.serverData().address().toString());
    if (this.state == State.WAITING_FOR_RESTART) {
      this.attempts = 0;
      this.joined();
    } else if (this.state == State.SENDING_COMMAND && this.attempts > 0) {
      this.set(State.IDLE, "tilbage på serveren");
    }
  }

  @Subscribe
  public void onDisconnect(ServerDisconnectEvent event) {
    this.emit("disconnect", event.serverData().address().toString());
  }

  @Subscribe
  public void onKick(ServerKickEvent event) {
    this.lastKick = Text.plain(event.reason());
    this.emit("kick", this.lastKick);
    if (event.serverData() != null) {
      this.target = event.serverData().copy();
    }
    String reason = this.lastKick.toLowerCase(Locale.ROOT);
    if (FINAL_REASONS.stream().anyMatch(reason::contains)) {
      this.set(State.IDLE, "forbinder ikke igen på grund af: " + this.lastKick);
      return;
    }
    switch (this.state) {
      case JOINING, WAITING_FOR_SERVER -> this.retryLater();
      case WAITING_FOR_RESTART, SENDING_COMMAND -> this.begin(this.command, "smidt af, forbinder igen");
      case IDLE -> {
        // Afvist på vej ind er spillerens eget forsøg. Kun den, der var inde, sættes ind igen
        if (event.context() == ServerKickEvent.Context.PLAY && this.target != null && this.enabled()
            && this.addon.configuration().autoReconnect().get()) {
          this.begin(this.configuredCommand(), "smidt af, forbinder igen");
        }
      }
    }
  }

  @Subscribe
  public void onTick(GameTickEvent event) {
    if (event.phase() != Phase.PRE || this.state == State.IDLE) {
      return;
    }
    if (!this.enabled()) {
      this.set(State.IDLE, "slået fra i indstillingerne");
      return;
    }
    if (now() > this.deadline) {
      this.set(State.IDLE, this.state == State.WAITING_FOR_RESTART
          ? "serveren genstartede ikke inden for tiden" : "gav op efter " + this.attempts + " forsøg");
      return;
    }
    if (now() < this.nextAction) {
      return;
    }
    switch (this.state) {
      case WAITING_FOR_SERVER -> this.ping();
      case JOINING -> this.retryLater();
      case SENDING_COMMAND -> this.sendCommand();
      default -> {
      }
    }
  }

  private void begin(String command, String note) {
    this.command = command;
    this.attempts = 0;
    this.run++;
    this.pinging = false;
    this.deadline = now() + GIVE_UP_AFTER;
    this.nextAction = now() + 1_000;
    this.set(State.WAITING_FOR_SERVER, note);
    int current = this.run;
    Notification.builder()
        .title(Component.text("Claude Bridge"))
        .text(Component.text("Forbinder til " + this.target.address() + ". Klik for at annullere."))
        .onClick(notification -> {
          if (this.run == current) {
            this.cancel("annulleret af spilleren");
          }
        })
        .buildAndPush();
  }

  private void ping() {
    if (Laby.labyAPI().serverController().isConnected() && Laby.labyAPI().minecraft().isIngame()) {
      this.set(State.IDLE, "spilleren er allerede på en server");
      return;
    }
    if (this.pinging) {
      return;
    }
    this.pinging = true;
    int current = this.run;
    Laby.references().serverPinger().pingServerAsync("claudebridge", this.target.address(), 5_000, false)
        .whenComplete((info, error) -> Laby.labyAPI().minecraft().executeOnRenderThread(() -> {
          if (this.run != current) {
            return;
          }
          this.pinging = false;
          if (this.state != State.WAITING_FOR_SERVER) {
            return;
          }
          if (error == null && info.getStatus() == ServerInfo.Status.SUCCESS) {
            this.connect();
          } else {
            this.nextAction = now() + PING_INTERVAL;
          }
        }));
  }

  private void connect() {
    this.attempts++;
    this.nextAction = now() + JOIN_TIMEOUT;
    this.set(State.JOINING, "forsøg " + this.attempts);
    Laby.labyAPI().serverController().joinServer(this.target.copy());
  }

  private void retryLater() {
    this.nextAction = now() + Math.min(MAX_BACKOFF, 3_000L * Math.max(1, this.attempts));
    this.set(State.WAITING_FOR_SERVER, "forsøg " + this.attempts + " lykkedes ikke, prøver igen");
  }

  private void joined() {
    if (this.command.isBlank()) {
      this.set(State.IDLE, "tilbage på serveren");
      return;
    }
    this.attempts = 0;
    this.nextAction = now() + COMMAND_DELAY;
    this.deadline = now() + COMMAND_GIVE_UP_AFTER;
    this.set(State.SENDING_COMMAND, "er på, sender " + this.command + " for at komme på den rigtige server");
  }

  private void sendCommand() {
    if (Laby.labyAPI().minecraft().getClientPlayer() == null) {
      return;
    }
    this.attempts++;
    this.nextAction = now() + COMMAND_INTERVAL;
    Laby.labyAPI().minecraft().chatExecutor().chat(this.command, false);
  }

  private void requireTarget() {
    if (this.target == null) {
      String last = Laby.labyAPI().minecraft().options().getLastKnownServer();
      if (last == null || last.isBlank()) {
        throw new CommandException("Kender ingen server endnu. Brug connect med en adresse");
      }
      this.remember(last);
    }
  }

  private void remember(String address) {
    this.target = ConnectableServerData.builder().name(address).address(ServerAddress.parse(address)).build();
  }

  private boolean enabled() {
    return this.addon.configuration().enabled().get();
  }

  private void set(State state, String note) {
    this.state = state;
    this.note = note;
    if (!note.isEmpty()) {
      this.emit("reconnect", state.name().toLowerCase(Locale.ROOT) + ": " + note);
    }
  }

  private void emit(String name, String text) {
    JsonObject json = new JsonObject();
    json.addProperty("type", "event");
    json.addProperty("event", name);
    json.addProperty("text", text);
    this.events.accept(json);
  }

  private static long now() {
    return System.currentTimeMillis();
  }
}
