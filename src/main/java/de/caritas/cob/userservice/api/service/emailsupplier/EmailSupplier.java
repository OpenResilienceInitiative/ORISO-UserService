package de.caritas.cob.userservice.api.service.emailsupplier;

import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.mailservice.generated.web.model.MailDTO;
import java.util.List;

/** Supplier to provide functionality to generate emails in several contexts. */
public interface EmailSupplier {

  String TEMPLATE_NEW_ENQUIRY_NOTIFICATION = "enquiry-notification-consultant";
  String TEMPLATE_NEW_DIRECT_ENQUIRY_NOTIFICATION = "direct-enquiry-notification-consultant";
  String TEMPLATE_ASSIGN_ENQUIRY_NOTIFICATION = "assign-enquiry-notification";
  String TEMPLATE_FREE_TEXT = "free-text";
  String TEMPLATE_INQUIRY_ACCEPTED_NOTIFICATION = "inquiry-accepted-notification";
  String TEMPLATE_ADDON_NOTIFICATION = "addon-notification";
  String TEMPLATE_ADDON_MESSAGE = "addon-message";
  String TEMPLATE_DAILY_ENQUIRY_NOTIFICATION = "daily-enquiry-notification";
  String TEMPLATE_REASSIGN_REQUEST_NOTIFICATION = "reassign-request-notification";
  String TEMPLATE_REASSIGN_CONFIRMATION_NOTIFICATION = "reassign-confirmation-notification";

  /** A colleague proposes to move one's appointment (ADR-032); rendered by OrisoEmailRenderer. */
  String TEMPLATE_CALENDAR_MOVE_PROPOSAL = "calendar-move-proposal";

  /**
   * Functionality to generate a list of {@link MailDTO} used in {@link EmailNotificationFacade}.
   *
   * @return the generated emails
   */
  List<MailDTO> generateEmails();
}
