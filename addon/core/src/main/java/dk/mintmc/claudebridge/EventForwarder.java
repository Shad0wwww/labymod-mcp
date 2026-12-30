package dk.mintmc.claudebridge;

import com.google.gson.JsonObject;
import net.labymod.api.event.Subscribe;
import net.labymod.api.event.client.chat.ChatReceiveEvent;

/** Sender chatten til bridgen, så Claude kan læse svar på kommandoer. */
public class EventForwarder {

  private final BridgeClient client;

  EventForwarder(BridgeClient client) {
    this.client = client;
  }

  @Subscribe
  public void onChat(ChatReceiveEvent event) {
    if (event.isCancelled()) {
      return;
    }
    JsonObject json = new JsonObject();
    json.addProperty("type", "event");
    json.addProperty("event", "chat");
    json.addProperty("text", event.chatMessage().getPlainText().replaceAll("§.", ""));
    this.client.sendEvent(json);
  }
}
