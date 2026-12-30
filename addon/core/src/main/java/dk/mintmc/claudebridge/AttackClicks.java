package dk.mintmc.claudebridge;

import net.labymod.api.reference.annotation.Referenceable;

/** Venstreklik, som LabyMods API ikke dækker: en tast, der holdes nede, tæller ikke som et slag. */
@Referenceable
public interface AttackClicks {

  /** Ét klik: slår den entity eller begynder på den blok, spilleren kigger på. */
  void click();

  /** Lader spillet grave videre, selv om vinduet ikke er i fokus. */
  void digInBackground(boolean active);
}
