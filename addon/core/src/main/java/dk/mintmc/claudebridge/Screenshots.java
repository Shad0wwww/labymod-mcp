package dk.mintmc.claudebridge;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;
import net.labymod.api.Laby;
import net.labymod.api.client.component.TranslatableComponent;
import net.labymod.api.client.screenshot.ScreenshotUtil;
import net.labymod.api.event.Phase;
import net.labymod.api.event.Priority;
import net.labymod.api.event.Subscribe;
import net.labymod.api.event.client.chat.ChatReceiveEvent;
import net.labymod.api.event.client.misc.ScreenshotNotificationEvent;
import net.labymod.api.event.client.misc.WriteScreenshotEvent;

/** Tager et skærmbillede uden at gemme det i spillerens screenshots-mappe. */
public class Screenshots {

  private static final int MAX_WIDTH = 1280;
  private static final int MAX_HEIGHT = 720;

  private volatile CompletableFuture<String> pending;
  /** Spillet skriver bagefter "Gemte skærmbillede" i chatten, men der er intet gemt. */
  private long hideMessageUntil;

  CompletableFuture<String> take() {
    CompletableFuture<String> future = new CompletableFuture<>();
    this.pending = future;
    Laby.labyAPI().minecraft().takeScreenshot();
    return future;
  }

  @Subscribe(Priority.FIRST)
  public void onChat(ChatReceiveEvent event) {
    if (System.currentTimeMillis() < this.hideMessageUntil
        && event.message() instanceof TranslatableComponent message
        && message.getKey().startsWith("screenshot.")) {
      event.setCancelled(true);
    }
  }

  @Subscribe(Priority.FIRST)
  public void onNotification(ScreenshotNotificationEvent event) {
    if (System.currentTimeMillis() < this.hideMessageUntil) {
      event.setCancelled(true);
    }
  }

  @Subscribe
  public void onWrite(WriteScreenshotEvent event) {
    CompletableFuture<String> future = this.pending;
    if (future == null || event.getPhase() != Phase.PRE) {
      return;
    }
    this.pending = null;
    this.hideMessageUntil = System.currentTimeMillis() + 2_000;
    event.setCancelled(true);
    try {
      BufferedImage image = ImageIO.read(new ByteArrayInputStream(event.getImage()));
      if (image == null) {
        throw new IOException("ukendt billedformat");
      }
      if (image.getWidth() > MAX_WIDTH || image.getHeight() > MAX_HEIGHT) {
        image = ScreenshotUtil.maxSize(image, MAX_WIDTH, MAX_HEIGHT);
      }
      BufferedImage opaque = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
      opaque.createGraphics().drawImage(image, 0, 0, null);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ImageIO.write(opaque, "jpg", out);
      future.complete(Base64.getEncoder().encodeToString(out.toByteArray()));
    } catch (IOException | RuntimeException e) {
      future.completeExceptionally(new CommandException("Kunne ikke læse skærmbilledet: " + e.getMessage()));
    }
  }
}
