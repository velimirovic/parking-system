package com.sep.parking.extension;

import com.sep.parking.common.security.CurrentUser;
import com.sep.parking.extension.ExtensionDtos.ExtensionQuote;
import com.sep.parking.extension.ExtensionDtos.ExtensionQuoteRequest;
import com.sep.parking.extension.ExtensionDtos.ExtensionRequest;
import com.sep.parking.session.SessionDtos.CreateSessionResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/sessions/{sessionId}/extensions")
public class ExtensionController {

    private final ExtensionService service;

    public ExtensionController(ExtensionService service) {
        this.service = service;
    }

    @PostMapping("/quote")
    public ExtensionQuote quote(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID sessionId,
                                @Valid @RequestBody ExtensionQuoteRequest request) {
        return service.quote(CurrentUser.id(jwt), sessionId, request.durationMinutes());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreateSessionResponse create(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID sessionId,
                                        @Valid @RequestBody ExtensionRequest request) {
        return service.create(CurrentUser.id(jwt), sessionId, request);
    }
}
