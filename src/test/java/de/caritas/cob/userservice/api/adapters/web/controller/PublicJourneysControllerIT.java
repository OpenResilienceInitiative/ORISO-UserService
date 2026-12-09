package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.model.JourneyImage;
import de.caritas.cob.userservice.api.port.out.JourneyImageRepository;
import de.caritas.cob.userservice.api.service.journey.PublicJourneyService;
import de.caritas.cob.userservice.api.service.journey.PublicJourneyService.PublicJourney;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** The journey an advice seeker runs is read before registering, so without a login (#2333). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
class PublicJourneysControllerIT {

  private static final String BASE = "/service/users/journeys";

  @Autowired private MockMvc mvc;
  @MockitoBean private PublicJourneyService service;
  @Autowired private JourneyImageRepository images;

  @Test
  void anyoneReadsTheJourneyOfARegistrationTopic() throws Exception {
    when(service.forRegistration(1L, null))
        .thenReturn(
            Optional.of(
                new PublicJourney(
                    "j1", Map.of("id", "j1"), null, Map.of("topicSelection", "multiple"))));
    mvc.perform(get(BASE + "/registration").param("topicId", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.journeyId").value("j1"))
        .andExpect(jsonPath("$.entry.topicSelection").value("multiple"))
        .andExpect(header().string("Cache-Control", "no-cache"));
  }

  @Test
  void noStoredJourneyIsAnEmptyAnswerSoTheFormOfTodayStays() throws Exception {
    when(service.forRegistration(anyLong(), any())).thenReturn(Optional.empty());
    mvc.perform(get(BASE + "/registration").param("topicId", "5"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.journey").doesNotExist());
  }

  @Test
  void withoutATopicTheAnswerCarriesOnlyTheEntry() throws Exception {
    when(service.forRegistration(null, null)).thenReturn(Optional.empty());
    when(service.registrationEntry()).thenReturn(Map.of("topicSelection", "multiple"));
    mvc.perform(get(BASE + "/registration"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.journey").doesNotExist())
        .andExpect(jsonPath("$.journeyId").doesNotExist())
        .andExpect(jsonPath("$.entry.topicSelection").value("multiple"));
  }

  @Test
  void anUnknownCentreIsNotFound() throws Exception {
    when(service.forRegistration(1L, 9L)).thenThrow(new NoSuchElementException("no agency"));
    mvc.perform(get(BASE + "/registration").param("topicId", "1").param("agencyId", "9"))
        .andExpect(status().isNotFound());
  }

  @Test
  void anyoneReadsTheJourneyBehindALink() throws Exception {
    when(service.forLink(anyString(), any()))
        .thenReturn(
            Optional.of(
                new PublicJourney("j2", Map.of("id", "j2"), Map.of("slug", "schulden"), null)));
    mvc.perform(get(BASE + "/links/schulden"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.link.slug").value("schulden"));
  }

  @Test
  void anyoneReadsAPictureOfTheScreenAfterTheRegistration() throws Exception {
    var bytes = new byte[] {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};
    var image = new JourneyImage();
    image.setId(UUID.randomUUID().toString());
    image.setContentType("image/webp");
    image.setData(bytes);
    images.saveAndFlush(image);

    for (var base : new String[] {BASE, "/users/journeys"}) {
      mvc.perform(get(base + "/images/" + image.getId()))
          .andExpect(status().isOk())
          .andExpect(content().bytes(bytes))
          .andExpect(header().string("Content-Type", "image/webp"))
          .andExpect(header().string("X-Content-Type-Options", "nosniff"))
          .andExpect(header().string("Content-Disposition", "inline"))
          .andExpect(header().string("Cache-Control", "public, max-age=31536000, immutable"));
    }
  }

  @Test
  void anUnknownOrMalformedPictureIsNotFound() throws Exception {
    for (var id :
        new String[] {
          UUID.randomUUID().toString(), "not-an-id", UUID.randomUUID().toString().toUpperCase()
        }) {
      mvc.perform(get(BASE + "/images/" + id)).andExpect(status().isNotFound());
    }
  }

  @Test
  void writingIsNotOpen() throws Exception {
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                BASE + "/links/schulden"))
        .andExpect(status().is4xxClientError());
  }
}
