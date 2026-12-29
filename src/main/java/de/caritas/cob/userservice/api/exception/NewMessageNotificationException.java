package de.caritas.cob.userservice.api.exception;

public class NewMessageNotificationException extends RuntimeException {

  private static final long serialVersionUID = 5573541126570935402L;

  public NewMessageNotificationException(String message) {
    super(message);
  }

  public NewMessageNotificationException(String message, Exception ex) {
    super(message, ex);
  }
}
