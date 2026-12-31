package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup.SentMessage;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class MatrixPictureLookupClientTest {

  private final RestTemplate restTemplate = new RestTemplate();
  private final MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
  private final MatrixSynapseService synapse = mock(MatrixSynapseService.class);
  private MatrixPictureLookupClient client;

  @BeforeEach
  void setUp() {
    var config = new MatrixConfig();
    config.setApiUrl("http://matrix");
    config.setServerName("x.example");
    when(synapse.getAdminToken()).thenReturn("admin-token");
    client = new MatrixPictureLookupClient(config, restTemplate, synapse, new ObjectMapper());
  }

  @Test
  void readsRoomSenderAndTimeOfAMessage() {
    answerEvent(
        "\"type\":\"m.room.encrypted\",\"room_id\":\"!r:x\",\"sender\":\"@ada:x\",\"origin_server_ts\":1000");

    assertThat(client.findMessage("$abc_-1"))
        .contains(new SentMessage("!r:x", "@ada:x", Instant.ofEpochMilli(1000)));
    server.verify();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"type\":\"m.room.member\",\"room_id\":\"!r:x\",\"sender\":\"@a:x\",\"origin_server_ts\":1",
        "\"type\":\"m.room.message\",\"state_key\":\"\",\"room_id\":\"!r:x\",\"sender\":\"@a:x\",\"origin_server_ts\":1",
        "\"type\":\"m.room.message\",\"room_id\":\"!r:x\",\"sender\":\"@a:x\"",
        "\"type\":\"m.room.message\",\"room_id\":\"!r:x\",\"origin_server_ts\":1",
        "\"type\":\"m.room.message\",\"sender\":\"@a:x\",\"origin_server_ts\":1"
      })
  void anythingButACompleteMessageIsNoAnswer(String fields) {
    answerEvent(fields);

    assertThat(client.findMessage("$abc_-1")).isEmpty();
  }

  @Test
  void readsWhoUploadedAFile() {
    server
        .expect(requestTo("http://matrix/_synapse/admin/v1/media/x.example/AbC-1"))
        .andExpect(header("Authorization", "Bearer admin-token"))
        .andRespond(
            withSuccess("{\"media_info\":{\"user_id\":\"@ada:x\"}}", MediaType.APPLICATION_JSON));

    assertThat(client.findUploader("mxc://x.example/AbC-1")).contains("@ada:x");
    server.verify();
  }

  @Test
  void aFileWithoutAKnownUploaderIsNoAnswer() {
    server
        .expect(requestTo("http://matrix/_synapse/admin/v1/media/x.example/AbC-1"))
        .andRespond(withSuccess("{\"media_info\":{\"user_id\":null}}", MediaType.APPLICATION_JSON));

    assertThat(client.findUploader("mxc://x.example/AbC-1")).isEmpty();
  }

  @Test
  void anOutageOrAMissingTokenIsNoAnswer() {
    server
        .expect(requestTo("http://matrix/_synapse/admin/v1/media/x.example/AbC-1"))
        .andRespond(withServerError());
    assertThat(client.findUploader("mxc://x.example/AbC-1")).isEmpty();

    when(synapse.getAdminToken()).thenReturn(null);
    assertThat(client.findMessage("$abc_-1")).isEmpty();
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "",
        "mxc://other.example/AbC-1",
        "mxc://x.example/../users",
        "mxc://x.example/a/b",
        "https://x.example/AbC-1"
      })
  void aFileThatIsNotOursIsNeverAskedFor(String contentUri) {
    assertThat(client.findUploader(contentUri)).isEmpty();
    server.verify();
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "abc", "$", "$a b", "$a?b"})
  void somethingThatIsNoEventIdIsNeverAskedFor(String eventId) {
    assertThat(client.findMessage(eventId)).isEmpty();
    server.verify();
  }

  private void answerEvent(String fields) {
    server
        .expect(requestTo("http://matrix/_synapse/admin/v1/fetch_event/%24abc_-1"))
        .andExpect(header("Authorization", "Bearer admin-token"))
        .andRespond(withSuccess("{\"event\":{" + fields + "}}", MediaType.APPLICATION_JSON));
  }
}
