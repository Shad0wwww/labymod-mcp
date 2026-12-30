package dk.mintmc.claudebridge;

/** En fejl, hvis tekst sendes tilbage til Claude, som den er. */
public class CommandException extends RuntimeException {

  public CommandException(String message) {
    super(message);
  }
}
