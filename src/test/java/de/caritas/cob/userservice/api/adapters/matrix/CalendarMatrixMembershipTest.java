package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

class CalendarMatrixMembershipTest {
  @Test
  void freshMarkerAndFilteredStateOnlyExposeRequestedJoinedMembers() {
    var rest = new RestTemplate();
    var server = MockRestServiceServer.bindTo(rest).build();
    var config = new MatrixConfig();
    config.setApiUrl("https://matrix.test");
    var synapse = mock(MatrixSynapseService.class);
    when(synapse.loginAsUserAccessToken("@me:test")).thenReturn("server-operations");
    var json = new ObjectMapper();
    var adapter = new CalendarMatrixMembership(config, rest, synapse, json);
    server
        .expect(
            req -> {
              var params = UriComponentsBuilder.fromUri(req.getURI()).build().getQueryParams();
              assertThat(params.getFirst("set_presence")).isEqualTo("offline");
              assertThat(params).doesNotContainKey("since");
              assertThat(req.getHeaders().getFirst("Authorization"))
                  .isEqualTo("Bearer server-operations");
            })
        .andRespond(withSuccess("{\"next_batch\":\"s1\"}", MediaType.APPLICATION_JSON));
    server
        .expect(
            req -> {
              var params = UriComponentsBuilder.fromUri(req.getURI()).build().getQueryParams();
              assertThat(params.getFirst("since")).isEqualTo("s1");
              assertThat(params.getFirst("full_state")).isEqualTo("true");
              var filter =
                  json.readTree(
                      org.springframework.web.util.UriUtils.decode(
                          params.getFirst("filter"), java.nio.charset.StandardCharsets.UTF_8));
              assertThat(filter.at("/room/state/types/0").asText()).isEqualTo("m.room.member");
              assertThat(filter.at("/room/timeline/types").size()).isZero();
              assertThat(filter.at("/room/state/rooms/0").asText()).isEqualTo("!r:test");
            })
        .andRespond(
            withSuccess(
                """
      {"rooms":{"join":{
        "!r:test":{"state":{"events":[
          {"type":"m.room.member","state_key":"@me:test","content":{"membership":"join"}},
          {"type":"m.room.member","state_key":"@former:test","content":{"membership":"leave"}}]}},
        "!other:test":{"state":{"events":[{"type":"m.room.member","state_key":"@foreign:test","content":{"membership":"join"}}]}}}}}
      """,
                MediaType.APPLICATION_JSON));
    assertThat(adapter.joinedMembers("@me:test", Set.of("!r:test")))
        .isEqualTo(java.util.Map.of("!r:test", Set.of("@me:test")));
    server.verify();
  }
}
