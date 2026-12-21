package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.service.matrix.CircleEndService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class CircleEndController {
  private final CircleEndService circles;
  private final AuthenticatedUser actor;

  public record Request(String sourceRoomId, String callId, String callRoomId, long deadline) {}

  @PostMapping({"/matrix/calls/circle/end", "/service/matrix/calls/circle/end"})
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void end(@RequestBody Request request) {
    circles.end(
        actor, request.sourceRoomId(), request.callId(), request.callRoomId(), request.deadline());
  }
}
