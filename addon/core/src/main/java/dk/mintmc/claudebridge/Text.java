package dk.mintmc.claudebridge;

import net.labymod.api.Laby;
import net.labymod.api.client.component.Component;
import net.labymod.api.client.component.TranslatableComponent;
import net.labymod.api.client.component.flattener.ComponentFlattener;
import net.labymod.api.client.component.serializer.plain.PlainTextComponentSerializer;

final class Text {

  private Text() {
  }

  static String plain(Component component) {
    if (component == null) {
      return "";
    }
    if (component instanceof TranslatableComponent message && message.getArguments().isEmpty()
        && message.getChildren().isEmpty()) {
      return Laby.labyAPI().minecraft().getTranslationOrDefault(message.getKey(), message.getKey());
    }
    return PlainTextComponentSerializer.of(ComponentFlattener.BASIC).serialize(component).replaceAll("§.", "");
  }
}
