package de.caritas.cob.userservice.api.service.mobilepushmessage;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.Notification;
import de.caritas.cob.userservice.api.service.LogService;
import java.nio.file.Files;
import lombok.SneakyThrows;
import org.apache.commons.io.FileUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/** Push service to send new message notifications via firebase to mobile devices. */
@Service
public class FirebasePushMessageService {

  @Value("${firebase.configuration.push-notifications.enabled}")
  private boolean isEnabled;

  @Value("${firebase.configuration.credentials.file.path}")
  private String firebaseConfiguration;

  @Value("${firebase.configuration.notification.message}")
  private String pushNotificationMessage;

  private volatile FirebaseMessaging firebaseMessaging;

  /** Whether device delivery must wait for the application-ready listener to install the client. */
  public boolean isAwaitingInitialization() {
    return isEnabled && firebaseMessaging == null;
  }

  /** Initializes the basic firebase configuration. */
  @SneakyThrows
  @EventListener(ApplicationReadyEvent.class)
  public void initializeFirebase() {
    if (this.isEnabled) {
      var path = FileUtils.getFile(firebaseConfiguration).toPath();
      var inputStream = Files.newInputStream(path);

      var options =
          FirebaseOptions.builder()
              .setCredentials(GoogleCredentials.fromStream(inputStream))
              .build();

      FirebaseApp.initializeApp(options);
      this.firebaseMessaging = FirebaseMessaging.getInstance();
    } else {
      LogService.logInfo("Firebase push notifications are disabled");
    }
  }

  /**
   * Sends a push notification message to mobile device with given registration token.
   *
   * @param registrationToken the mobile device identifier
   */
  public void pushNewMessageEvent(String registrationToken) {
    send(registrationToken, pushNotificationMessage);
  }

  public void pushAppointmentReminder(String token, String title) {
    send(token, title);
  }

  private void send(String registrationToken, String body) {
    if (!this.isEnabled) {
      return;
    }
    var message =
        Message.builder()
            .setNotification(Notification.builder().setBody(body).build())
            .setToken(registrationToken)
            .build();

    try {
      this.firebaseMessaging.send(message);
    } catch (FirebaseMessagingException e) {
      LogService.logWarn(e);
    }
  }
}
