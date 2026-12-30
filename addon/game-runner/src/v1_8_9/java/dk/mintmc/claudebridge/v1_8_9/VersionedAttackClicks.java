package dk.mintmc.claudebridge.v1_8_9;

import dk.mintmc.claudebridge.AttackClicks;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.labymod.api.models.Implements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;

@Singleton
@Implements(AttackClicks.class)
public class VersionedAttackClicks implements AttackClicks {

  @Inject
  public VersionedAttackClicks() {
  }

  @Override
  public void click() {
    KeyBinding.onTick(Minecraft.getMinecraft().gameSettings.keyBindAttack.getKeyCode());
  }

  @Override
  public void digInBackground(boolean active) {
    Minecraft.getMinecraft().inGameHasFocus = active;
  }
}
