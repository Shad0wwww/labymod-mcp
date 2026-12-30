package dk.mintmc.claudebridge;

import dk.mintmc.claudebridge.core.generated.DefaultReferenceStorage;
import net.labymod.api.addon.LabyAddon;
import net.labymod.api.models.addon.annotation.AddonMain;

@AddonMain
public class ClaudeBridgeAddon extends LabyAddon<BridgeConfiguration> {

  @Override
  protected void enable() {
    this.registerSettingCategory();

    InputController input = new InputController(this.attackClicks());
    Reconnector reconnector = new Reconnector(this);
    Screenshots screenshots = new Screenshots();
    Commands commands = new Commands(this, input, reconnector, screenshots);
    BridgeClient client = new BridgeClient(this, commands, input);
    reconnector.onEvent(client::sendEvent);

    this.registerListener(input);
    this.registerListener(reconnector);
    this.registerListener(screenshots);
    this.registerListener(new EventForwarder(client));
    client.start();
  }

  private AttackClicks attackClicks() {
    try {
      return ((DefaultReferenceStorage) this.referenceStorageAccessor()).attackClicks();
    } catch (RuntimeException | LinkageError e) {
      this.logger().info("Slag på mobs og spillere understøttes ikke i denne Minecraft-version");
      return null;
    }
  }

  @Override
  protected Class<BridgeConfiguration> configurationClass() {
    return BridgeConfiguration.class;
  }
}
