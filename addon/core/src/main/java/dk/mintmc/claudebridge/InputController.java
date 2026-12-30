package dk.mintmc.claudebridge;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.labymod.api.Laby;
import net.labymod.api.client.entity.player.ClientPlayer;
import net.labymod.api.client.gui.screen.ScreenInstance;
import net.labymod.api.client.gui.screen.container.ContainerScreenView;
import net.labymod.api.client.gui.window.Window;
import net.labymod.api.client.options.MinecraftInputMapping;
import net.labymod.api.client.options.MinecraftOptions;
import net.labymod.api.event.Phase;
import net.labymod.api.event.Subscribe;
import net.labymod.api.event.client.gui.screen.ScreenDisplayEvent;
import net.labymod.api.event.client.lifecycle.GameTickEvent;

/** Holder taster nede og går mod et punkt. Alt undtagen {@link #releaseAll} kaldes på spillets egen tråd. */
public class InputController {

  static final Map<String, String> KEYS = Map.of(
      "forward", "key.forward",
      "back", "key.back",
      "left", "key.left",
      "right", "key.right",
      "jump", "key.jump",
      "sneak", "key.sneak",
      "sprint", "key.sprint",
      "attack", "key.attack",
      "use", "key.use");

  /** Så længe holdes pausemenuen væk efter et klik, så serveren kan nå at åbne en kiste. */
  private static final long AFTER_CLICK = 1_000;

  /** Spillet ignorerer venstreklik i de første ticks, efter at en skærm er lukket. */
  private static final int ATTACK_DELAY = 3;

  /** Tast -> antal ticks tilbage. */
  private final Map<String, Integer> held = new HashMap<>();
  private Walk walk;
  private long clickingUntil;
  private boolean digging;
  private int attackDelay;
  /** Findes kun i de versioner, addonet har egen kode til. */
  private final AttackClicks attackClicks;

  InputController(AttackClicks attackClicks) {
    this.attackClicks = attackClicks;
  }

  void hold(String key, int ticks) {
    if (key.equals("attack") || key.equals("use")) {
      this.clickingUntil = System.currentTimeMillis() + ticks * 50L + AFTER_CLICK;
      Window window = Laby.labyAPI().minecraft().minecraftWindow();
      if (!window.isFocused() && isPauseMenu(window.currentScreen())) {
        window.closeScreen();
        if (key.equals("attack")) {
          this.held.put(key, ticks);
          this.attackDelay = ATTACK_DELAY;
          return;
        }
      }
    }
    this.held.put(key, ticks);
    this.press(key);
  }

  private void press(String key) {
    this.mapping(key).press();
    if (key.equals("attack") && this.attackClicks != null) {
      this.attackClicks.click();
    }
  }

  /** Er spillet i baggrunden, åbner det selv pausemenuen, og med en skærm åben virker klik ikke. */
  @Subscribe
  public void onScreen(ScreenDisplayEvent event) {
    if (System.currentTimeMillis() < this.clickingUntil
        && Laby.labyAPI().minecraft().isIngame()
        && !Laby.labyAPI().minecraft().minecraftWindow().isFocused()
        && isPauseMenu(event.getScreen())) {
      event.setScreen(null);
    }
  }

  private static boolean isPauseMenu(ScreenInstance screen) {
    return screen != null && screen.wrap().isPauseScreen() && ContainerScreenView.of(screen) == null;
  }

  CompletableFuture<String> walkTo(double x, double z, double within, int maxTicks) {
    this.stop();
    this.walk = new Walk(x, z, within, maxTicks);
    return this.walk.result;
  }

  void stop() {
    this.held.keySet().forEach(key -> this.mapping(key).unpress());
    this.held.clear();
    this.attackDelay = 0;
    this.endWalk("stoppet");
  }

  void releaseAll() {
    Laby.labyAPI().minecraft().executeOnRenderThread(this::stop);
  }

  @Subscribe
  public void onTick(GameTickEvent event) {
    if (event.phase() != Phase.PRE) {
      return;
    }
    ClientPlayer player = Laby.labyAPI().minecraft().getClientPlayer();
    if (player == null) {
      if (!this.held.isEmpty() || this.walk != null) {
        this.stop();
      }
      return;
    }
    if (this.walk != null) {
      this.tickWalk(player);
    }
    Iterator<Map.Entry<String, Integer>> iterator = this.held.entrySet().iterator();
    while (iterator.hasNext()) {
      Map.Entry<String, Integer> entry = iterator.next();
      if (entry.getKey().equals("attack") && this.attackDelay > 0) {
        if (--this.attackDelay == 0) {
          this.press("attack");
        }
        continue;
      }
      MinecraftInputMapping mapping = this.mapping(entry.getKey());
      if (entry.getValue() <= 0) {
        mapping.unpress();
        iterator.remove();
        continue;
      }
      entry.setValue(entry.getValue() - 1);
      // En skærm, der åbner, slipper alle taster
      if (!mapping.isDown()) {
        mapping.press();
      }
    }
    if (this.attackClicks != null) {
      boolean dig = this.held.containsKey("attack") && this.attackDelay == 0
          && !Laby.labyAPI().minecraft().minecraftWindow().isFocused()
          && !Laby.labyAPI().minecraft().minecraftWindow().isScreenOpened();
      if (dig || this.digging) {
        this.attackClicks.digInBackground(dig || Laby.labyAPI().minecraft().isMouseLocked());
      }
      this.digging = dig;
    }
  }

  private void tickWalk(ClientPlayer player) {
    double dx = this.walk.x - player.position().getX();
    double dz = this.walk.z - player.position().getZ();
    double distance = Math.sqrt(dx * dx + dz * dz);
    if (distance <= this.walk.within) {
      this.endWalk("fremme");
      return;
    }
    if (this.walk.ticks++ >= this.walk.maxTicks) {
      this.endWalk("nåede det ikke i tide, " + Math.round(distance) + " blokke fra målet");
      return;
    }
    if (this.walk.ticks % 20 == 0) {
      // Under en halv blok på et sekund: noget står i vejen, som et hop ikke klarer
      this.walk.stuck = this.walk.lastDistance - distance < 0.5 ? this.walk.stuck + 1 : 0;
      this.walk.lastDistance = distance;
      if (this.walk.stuck >= 3) {
        this.endWalk("sidder fast, " + Math.round(distance) + " blokke fra målet");
        return;
      }
    }
    player.setRotationYaw(nearestYaw(player.getRotationYaw(), dx, dz));
    this.held.put("forward", 2);
    if (this.walk.stuck > 0) {
      this.held.put("jump", 2);
    }
  }

  private void endWalk(String outcome) {
    if (this.walk == null) {
      return;
    }
    Walk ended = this.walk;
    this.walk = null;
    for (String key : new String[]{"forward", "jump"}) {
      if (this.held.remove(key) != null) {
        this.mapping(key).unpress();
      }
    }
    ended.result.complete(outcome);
  }

  /** Samme retning som (dx, dz), men uden at dreje mere end en halv omgang fra den nuværende. */
  static float nearestYaw(float current, double dx, double dz) {
    return nearestYaw(current, (float) Math.toDegrees(Math.atan2(-dx, dz)));
  }

  static float nearestYaw(float current, float wanted) {
    float difference = (wanted - current) % 360;
    if (difference > 180) {
      difference -= 360;
    } else if (difference < -180) {
      difference += 360;
    }
    return current + difference;
  }

  private MinecraftInputMapping mapping(String key) {
    MinecraftOptions options = Laby.labyAPI().minecraft().options();
    MinecraftInputMapping mapping = switch (key) {
      case "attack" -> options.attackInput();
      case "use" -> options.useItemInput();
      case "sprint" -> options.sprintInput();
      case "sneak" -> options.sneakInput();
      default -> options.getInputMapping(KEYS.get(key));
    };
    if (mapping == null) {
      throw new CommandException("Tasten " + key + " findes ikke i denne version");
    }
    return mapping;
  }

  private static class Walk {

    private final double x;
    private final double z;
    private final double within;
    private final int maxTicks;
    private final CompletableFuture<String> result = new CompletableFuture<>();
    private double lastDistance = Double.MAX_VALUE;
    private int ticks;
    private int stuck;

    private Walk(double x, double z, double within, int maxTicks) {
      this.x = x;
      this.z = z;
      this.within = within;
      this.maxTicks = maxTicks;
    }
  }
}
