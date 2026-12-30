package dk.mintmc.claudebridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.labymod.api.Laby;
import net.labymod.api.client.Minecraft;
import net.labymod.api.client.component.Component;
import net.labymod.api.client.entity.Entity;
import net.labymod.api.client.entity.player.ClientPlayer;
import net.labymod.api.client.gui.screen.ScreenWrapper;
import net.labymod.api.client.gui.screen.container.ContainerClickType;
import net.labymod.api.client.gui.screen.container.ContainerScreenView;
import net.labymod.api.client.gui.screen.container.ContainerSlotView;
import net.labymod.api.client.network.NetworkPlayerInfo;
import net.labymod.api.client.network.server.ServerData;
import net.labymod.api.client.scoreboard.DisplaySlot;
import net.labymod.api.client.scoreboard.Scoreboard;
import net.labymod.api.client.scoreboard.ScoreboardObjective;
import net.labymod.api.client.scoreboard.ScoreboardScore;
import net.labymod.api.client.scoreboard.ScoreboardTeam;
import net.labymod.api.client.world.item.ItemStack;
import net.labymod.api.client.world.phys.hit.BlockHitResult;
import net.labymod.api.client.world.phys.hit.HitResult;
import net.labymod.api.util.math.position.Position;
import net.labymod.api.util.math.vector.IntVector3;

/** Det, Claude kan bede klienten om. Alt køres på spillets egen tråd. */
class Commands {

  private static final int TICKS_PER_SECOND = 20;
  private static final int MAX_HOLD_MS = 30_000;
  private static final int MAX_CHAT_LENGTH = 256;
  private static final int SCOREBOARD_LINES = 15;

  private final ClaudeBridgeAddon addon;
  private final InputController input;
  private final Reconnector reconnector;
  private final Screenshots screenshots;

  Commands(ClaudeBridgeAddon addon, InputController input, Reconnector reconnector, Screenshots screenshots) {
    this.addon = addon;
    this.input = input;
    this.reconnector = reconnector;
    this.screenshots = screenshots;
  }

  CompletableFuture<JsonElement> run(String method, JsonObject params) {
    CompletableFuture<JsonElement> future = new CompletableFuture<>();
    Laby.labyAPI().minecraft().executeOnRenderThread(() -> {
      try {
        this.execute(method, params).whenComplete((result, error) -> {
          if (error == null) {
            future.complete(result);
          } else {
            future.completeExceptionally(error);
          }
        });
      } catch (Throwable t) {
        // Også Error: ellers ville kalderen vente forgæves, og spillet kunne gå ned
        future.completeExceptionally(t);
      }
    });
    return future;
  }

  private CompletableFuture<JsonElement> execute(String method, JsonObject params) {
    return switch (method) {
      case "status" -> done(this.status());
      case "players" -> done(this.players());
      case "scoreboard" -> done(this.scoreboard());
      case "gui" -> done(this.gui());
      case "inventory" -> done(this.inventory());
      case "screenshot" -> this.screenshots.take().orTimeout(10, TimeUnit.SECONDS).thenApply(image -> {
        JsonObject json = new JsonObject();
        json.addProperty("jpeg", image);
        return json;
      });
      case "connect" -> {
        this.reconnector.join(string(params, "address"));
        yield done(this.reconnector.describe());
      }
      case "disconnect" -> {
        this.reconnector.cancel("afbrudt af Claude");
        Laby.labyAPI().serverController().leaveServer();
        yield done(this.reconnector.describe());
      }
      case "expect_restart" -> {
        this.reconnector.expectRestart(this.command(params), 1_000L * integer(params, "timeout_seconds", 600));
        yield done(this.reconnector.describe());
      }
      case "reconnect" -> {
        this.reconnector.reconnectNow(this.command(params));
        yield done(this.reconnector.describe());
      }
      case "cancel_reconnect" -> {
        this.reconnector.cancel("annulleret af Claude");
        yield done(this.reconnector.describe());
      }
      case "set_reconnect" -> done(this.setReconnect(params));
      default -> {
        if (!this.addon.configuration().allowControl().get()) {
          throw new CommandException("Spilleren har slået styring fra i addonets indstillinger");
        }
        yield this.control(method, params);
      }
    };
  }

  private CompletableFuture<JsonElement> control(String method, JsonObject params) {
    ClientPlayer player = this.player();
    Minecraft minecraft = Laby.labyAPI().minecraft();
    return switch (method) {
      case "chat" -> {
        String text = string(params, "text");
        if (text.isBlank() || text.length() > MAX_CHAT_LENGTH || text.contains("\n") || text.contains("§")) {
          throw new CommandException("Teksten skal være 1-" + MAX_CHAT_LENGTH + " tegn på én linje og uden §");
        }
        minecraft.chatExecutor().chat(text, false);
        yield ok();
      }
      case "hold_keys" -> {
        int ms = integer(params, "ms", 250);
        if (ms < 1 || ms > MAX_HOLD_MS) {
          throw new CommandException("ms skal være 1-" + MAX_HOLD_MS);
        }
        List<String> keys = new ArrayList<>();
        params.getAsJsonArray("keys").forEach(key -> keys.add(key.getAsString()));
        for (String key : keys) {
          if (!InputController.KEYS.containsKey(key)) {
            throw new CommandException("Ukendt tast " + key + ". Vælg mellem " + InputController.KEYS.keySet());
          }
        }
        keys.forEach(key -> this.input.hold(key, Math.max(1, ms * TICKS_PER_SECOND / 1_000)));
        yield ok();
      }
      case "stop" -> {
        this.input.stop();
        yield ok();
      }
      case "walk_to" -> this.input.walkTo(number(params, "x"), number(params, "z"),
          params.has("within") ? number(params, "within") : 0.7,
          integer(params, "timeout_seconds", 30) * TICKS_PER_SECOND).thenApply(outcome -> {
            JsonObject json = new JsonObject();
            json.addProperty("outcome", outcome);
            json.add("position", position(player));
            return json;
          });
      case "look" -> {
        this.look(player, params);
        yield done(position(player));
      }
      case "select_slot" -> {
        int slot = integer(params, "slot", 0);
        if (slot < 0 || slot > 8) {
          throw new CommandException("slot skal være 0-8");
        }
        player.inventory().setSelectedIndex(slot);
        yield ok();
      }
      case "drop" -> {
        player.dropSelectedItem(params.has("whole_stack") && params.get("whole_stack").getAsBoolean());
        yield ok();
      }
      case "click_slot" -> done(this.clickSlot(params));
      case "close_gui" -> {
        ContainerScreenView view = this.container();
        if (view != null) {
          view.close();
        } else {
          minecraft.minecraftWindow().closeScreen();
        }
        yield ok();
      }
      case "open_inventory" -> {
        minecraft.minecraftWindow().displayScreen("inventory");
        yield ok();
      }
      default -> throw new CommandException("Addonet kender ikke " + method + ". Er jar'en for gammel?");
    };
  }

  private JsonObject status() {
    Minecraft minecraft = Laby.labyAPI().minecraft();
    JsonObject json = new JsonObject();
    json.addProperty("account", Laby.labyAPI().getName());
    json.addProperty("minecraft", minecraft.getVersion());
    json.addProperty("labymod", Laby.labyAPI().getVersion());
    json.addProperty("control_allowed", this.addon.configuration().allowControl().get());
    json.addProperty("window_focused", minecraft.minecraftWindow().isFocused());
    json.addProperty("screen", screenName(minecraft));
    ServerData server = Laby.labyAPI().serverController().getCurrentServerData();
    boolean ingame = minecraft.isIngame();
    json.addProperty("ingame", ingame);
    json.addProperty("server", ingame && server != null ? server.address().toString() : "");
    json.add("reconnect", this.reconnector.describe());
    ClientPlayer player = minecraft.getClientPlayer();
    if (ingame && player != null) {
      json.add("position", position(player));
      json.addProperty("health", player.getHealth());
      json.addProperty("max_health", player.getMaximalHealth());
      json.addProperty("food", player.foodData().getFoodLevel());
      json.addProperty("game_mode", String.valueOf(player.gameMode()));
      json.addProperty("dimension", String.valueOf(minecraft.clientWorld().dimension()));
      json.addProperty("selected_slot", player.inventory().getSelectedIndex());
      json.add("held", item(player.getMainHandItemStack()));
      json.add("looking_at", this.target(minecraft));
      json.add("nearby", this.nearby(minecraft, player));
    }
    return json;
  }

  private JsonObject target(Minecraft minecraft) {
    JsonObject json = new JsonObject();
    Entity entity = minecraft.getTargetEntity();
    HitResult hit = minecraft.getHitResult();
    if (entity != null) {
      json.addProperty("entity", Text.plain(entity.nameComponent()));
    } else if (hit instanceof BlockHitResult block && hit.type() == HitResult.HitType.BLOCK) {
      IntVector3 at = block.getBlockPosition();
      json.addProperty("block", String.valueOf(minecraft.clientWorld().getBlockState(at).block().id()));
      json.addProperty("x", at.getX());
      json.addProperty("y", at.getY());
      json.addProperty("z", at.getZ());
    }
    return json;
  }

  private JsonArray nearby(Minecraft minecraft, ClientPlayer player) {
    JsonArray array = new JsonArray();
    minecraft.clientWorld().getEntities().stream()
        .filter(entity -> entity != player && entity.getDistanceSquared(player) < 32 * 32)
        .sorted(Comparator.comparingDouble(entity -> entity.getDistanceSquared(player)))
        .limit(20)
        .forEach(entity -> {
          JsonObject json = new JsonObject();
          json.addProperty("name", Text.plain(entity.nameComponent()));
          json.addProperty("type", String.valueOf(entity.entityId()));
          json.addProperty("x", round(entity.position().getX()));
          json.addProperty("y", round(entity.position().getY()));
          json.addProperty("z", round(entity.position().getZ()));
          array.add(json);
        });
    return array;
  }

  private JsonObject players() {
    this.player();
    JsonArray array = new JsonArray();
    for (NetworkPlayerInfo info : Laby.labyAPI().minecraft().getClientPacketListener().getNetworkPlayerInfos()) {
      JsonObject json = new JsonObject();
      json.addProperty("name", info.profile().getUsername());
      json.addProperty("display", Text.plain(info.displayName()));
      json.addProperty("ping", info.getCurrentPing());
      array.add(json);
    }
    JsonObject json = new JsonObject();
    json.add("players", array);
    return json;
  }

  private JsonObject scoreboard() {
    this.player();
    JsonObject json = new JsonObject();
    JsonArray lines = new JsonArray();
    json.add("lines", lines);
    Scoreboard scoreboard = Laby.labyAPI().minecraft().getScoreboard();
    ScoreboardObjective objective = scoreboard == null ? null : scoreboard.getObjective(DisplaySlot.SIDEBAR);
    if (objective == null) {
      return json;
    }
    json.addProperty("title", Text.plain(objective.getTitle()));
    scoreboard.getScores(objective).stream()
        .sorted(Comparator.comparingInt(ScoreboardScore::getValue).reversed())
        .limit(SCOREBOARD_LINES)
        .forEach(score -> {
          ScoreboardTeam team = scoreboard.teamByEntry(score.getName());
          Component name = Component.text(score.getName());
          lines.add(Text.plain(team == null ? name : team.formatDisplayName(name)));
        });
    return json;
  }

  private JsonObject gui() {
    JsonObject json = new JsonObject();
    json.addProperty("screen", screenName(Laby.labyAPI().minecraft()));
    ContainerScreenView view = this.container();
    json.addProperty("container", view != null);
    if (view == null) {
      return json;
    }
    json.addProperty("title", Text.plain(view.title()));
    JsonArray slots = new JsonArray();
    int containerSlots = 0;
    for (int i = 0; i < view.slotCount(); i++) {
      ContainerSlotView slot = view.slot(i);
      if (!slot.isPlayerInventory()) {
        containerSlots++;
      }
      if (isEmpty(slot.itemStack())) {
        continue;
      }
      JsonObject entry = item(slot.itemStack());
      entry.addProperty("slot", slot.index());
      entry.addProperty("section", slot.section().name().toLowerCase(Locale.ROOT));
      slots.add(entry);
    }
    json.addProperty("container_slots", containerSlots);
    json.add("items", slots);
    json.add("cursor", item(view.carriedItem()));
    return json;
  }

  private JsonObject inventory() {
    ClientPlayer player = this.player();
    JsonArray items = new JsonArray();
    for (int i = 0; i < 40; i++) {
      ItemStack stack = player.inventory().itemStackAt(i);
      if (!isEmpty(stack)) {
        JsonObject entry = item(stack);
        entry.addProperty("inventory_index", i);
        items.add(entry);
      }
    }
    JsonObject json = new JsonObject();
    json.addProperty("selected_slot", player.inventory().getSelectedIndex());
    json.add("items", items);
    return json;
  }

  private JsonObject clickSlot(JsonObject params) {
    ContainerScreenView view = this.container();
    if (view == null) {
      throw new CommandException("Der er ingen kiste eller menu åben");
    }
    int slot = integer(params, "slot", -1);
    if (slot < 0 || slot >= view.slotCount()) {
      throw new CommandException("slot skal være 0-" + (view.slotCount() - 1));
    }
    String click = params.has("click") ? params.get("click").getAsString() : "left";
    boolean clicked = switch (click) {
      case "left" -> view.clickSlot(slot, 0, ContainerClickType.PICKUP);
      case "right" -> view.clickSlot(slot, 1, ContainerClickType.PICKUP);
      case "shift_left" -> view.clickSlot(slot, 0, ContainerClickType.QUICK_MOVE);
      case "shift_right" -> view.clickSlot(slot, 1, ContainerClickType.QUICK_MOVE);
      case "middle" -> view.clickSlot(slot, 2, ContainerClickType.CLONE);
      case "drop" -> view.clickSlot(slot, 0, ContainerClickType.THROW);
      default -> throw new CommandException("Ukendt klik " + click);
    };
    JsonObject json = new JsonObject();
    json.addProperty("clicked", clicked);
    return json;
  }

  private void look(ClientPlayer player, JsonObject params) {
    float yaw = player.getRotationYaw();
    float pitch = player.getRotationPitch();
    if (params.has("x")) {
      Position from = player.position();
      double dx = number(params, "x") - from.getX();
      double dy = number(params, "y") - (from.getY() + player.getEyeHeight());
      double dz = number(params, "z") - from.getZ();
      yaw = InputController.nearestYaw(yaw, dx, dz);
      pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
    } else {
      yaw = params.has("yaw") ? InputController.nearestYaw(yaw, (float) number(params, "yaw")) : yaw;
      pitch = params.has("pitch") ? (float) number(params, "pitch") : pitch;
    }
    player.setRotationYaw(yaw);
    player.setRotationPitch(Math.max(-90, Math.min(90, pitch)));
  }

  private JsonObject setReconnect(JsonObject params) {
    if (params.has("auto_reconnect")) {
      this.addon.configuration().autoReconnect().set(params.get("auto_reconnect").getAsBoolean());
    }
    if (params.has("rejoin_command")) {
      this.addon.configuration().rejoinCommand().set(this.command(params, "rejoin_command"));
    }
    this.addon.saveConfiguration();
    return this.reconnector.describe();
  }

  /** Kommandoen i kaldet, ellers den fra indstillingerne. */
  private String command(JsonObject params) {
    return params.has("command") ? this.command(params, "command") : this.reconnector.configuredCommand();
  }

  private String command(JsonObject params, String key) {
    String command = string(params, key).trim();
    if (!command.isEmpty() && (!command.startsWith("/") || command.length() > MAX_CHAT_LENGTH)) {
      throw new CommandException("Kommandoen skal starte med /");
    }
    return command;
  }

  private ContainerScreenView container() {
    ScreenWrapper screen = Laby.labyAPI().minecraft().minecraftWindow().currentScreen();
    return screen == null ? null : ContainerScreenView.of(screen);
  }

  private ClientPlayer player() {
    ClientPlayer player = Laby.labyAPI().minecraft().getClientPlayer();
    if (player == null) {
      throw new CommandException("Spilleren er ikke på en server lige nu");
    }
    return player;
  }

  private static String screenName(Minecraft minecraft) {
    if (!minecraft.minecraftWindow().isScreenOpened()) {
      return "";
    }
    String name = minecraft.minecraftWindow().getCurrentScreenName();
    if (name != null) {
      return name;
    }
    Object screen = minecraft.minecraftWindow().getCurrentVersionedScreen();
    return screen == null ? "ukendt" : screen.getClass().getSimpleName();
  }

  private static JsonObject position(ClientPlayer player) {
    JsonObject json = new JsonObject();
    json.addProperty("x", round(player.position().getX()));
    json.addProperty("y", round(player.position().getY()));
    json.addProperty("z", round(player.position().getZ()));
    json.addProperty("yaw", round(InputController.nearestYaw(0, player.getRotationYaw())));
    json.addProperty("pitch", round(player.getRotationPitch()));
    return json;
  }

  private static boolean isEmpty(ItemStack stack) {
    return stack == null || stack.isAir() || stack.getSize() <= 0;
  }

  private static JsonObject item(ItemStack stack) {
    JsonObject json = new JsonObject();
    if (isEmpty(stack)) {
      return json;
    }
    json.addProperty("id", String.valueOf(stack.getIdentifier()));
    json.addProperty("name", Text.plain(stack.getDisplayName()));
    json.addProperty("count", stack.getSize());
    JsonArray lore = new JsonArray();
    List<Component> tooltip = stack.getTooltipLines(false);
    // Første linje er navnet
    tooltip.stream().skip(1).map(Text::plain).forEach(lore::add);
    if (!lore.isEmpty()) {
      json.add("lore", lore);
    }
    return json;
  }

  private static double round(double value) {
    return Math.round(value * 100) / 100.0;
  }

  private static String string(JsonObject params, String key) {
    if (!params.has(key)) {
      throw new CommandException(key + " mangler");
    }
    return params.get(key).getAsString();
  }

  private static double number(JsonObject params, String key) {
    if (!params.has(key)) {
      throw new CommandException(key + " mangler");
    }
    return params.get(key).getAsDouble();
  }

  private static int integer(JsonObject params, String key, int fallback) {
    return params.has(key) ? params.get(key).getAsInt() : fallback;
  }

  private static CompletableFuture<JsonElement> done(JsonElement result) {
    return CompletableFuture.completedFuture(result);
  }

  private static CompletableFuture<JsonElement> ok() {
    JsonObject json = new JsonObject();
    json.addProperty("ok", true);
    return done(json);
  }
}
