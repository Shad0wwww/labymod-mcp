package dk.mintmc.claudebridge;

import net.labymod.api.addon.AddonConfig;
import net.labymod.api.client.gui.screen.widget.widgets.input.SwitchWidget.SwitchSetting;
import net.labymod.api.client.gui.screen.widget.widgets.input.TextFieldWidget.TextFieldSetting;
import net.labymod.api.configuration.loader.annotation.ConfigName;
import net.labymod.api.configuration.loader.property.ConfigProperty;

@ConfigName("settings")
public class BridgeConfiguration extends AddonConfig {

  @SwitchSetting
  private final ConfigProperty<Boolean> enabled = new ConfigProperty<>(true);

  /** Fra: Claude kan stadig se status og forbinde igen, men ikke skrive, gå eller klikke. */
  @SwitchSetting
  private final ConfigProperty<Boolean> allowControl = new ConfigProperty<>(true);

  @SwitchSetting
  private final ConfigProperty<Boolean> autoReconnect = new ConfigProperty<>(true);

  /** Fx "/server skygen", hvis proxyen sætter dig i en lobby. Tom = ingen kommando. */
  @TextFieldSetting
  private final ConfigProperty<String> rejoinCommand = new ConfigProperty<>("");

  @Override
  public ConfigProperty<Boolean> enabled() {
    return this.enabled;
  }

  public ConfigProperty<Boolean> allowControl() {
    return this.allowControl;
  }

  public ConfigProperty<Boolean> autoReconnect() {
    return this.autoReconnect;
  }

  public ConfigProperty<String> rejoinCommand() {
    return this.rejoinCommand;
  }
}
