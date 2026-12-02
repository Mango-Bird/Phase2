package sa.uet.digitalwallet_system.notification.adapter.in.web;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sa.uet.digitalwallet_system.notification.api.*;
import sa.uet.digitalwallet_system.platform.api.web.ApiResponse;

@RestController
@RequestMapping(value = "/api/v2/notifications", produces = "application/json")
@RequiredArgsConstructor
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "bearerAuth")
public final class NotificationController {
    private final NotificationQueryApi notifications;

    @GetMapping
    public ApiResponse<NotificationSlice> inbox(@AuthenticationPrincipal Long actor,
                                                 @RequestParam(required = false) String cursor,
                                                 @RequestParam(required = false) Integer limit) {
        return ApiResponse.success(notifications.inbox(actor, new InboxQuery(cursor, limit)));
    }
}
