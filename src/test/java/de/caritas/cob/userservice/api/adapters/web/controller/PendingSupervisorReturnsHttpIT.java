package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@ActiveProfiles("testing")
@AutoConfigureMockMvc(addFilters = false)
class PendingSupervisorReturnsHttpIT {
  @Autowired MockMvc mvc;
  @MockitoBean UserAccountService accounts;
  @MockitoBean SessionSupervisorFacade supervisors;

  @Test
  void writesTheStandInNameKeyForNamedAndNamelessReturns() throws Exception {
    var actor = new Consultant();
    when(accounts.retrieveValidatedConsultant()).thenReturn(actor);
    when(supervisors.pendingReturns(actor))
        .thenReturn(
            List.of(
                new SessionSupervisorFacade.PendingReturn(1L, 42L, "Alex"),
                new SessionSupervisorFacade.PendingReturn(2L, 43L, null)));
    mvc.perform(get("/users/sessions/supervision/returns"))
        .andExpect(status().isOk())
        .andExpect(
            content()
                .json(
                    """
        [{"id":1,"sessionId":42,"standInName":"Alex"},{"id":2,"sessionId":43,"standInName":null}]
        """,
                    JsonCompareMode.STRICT));
  }
}
