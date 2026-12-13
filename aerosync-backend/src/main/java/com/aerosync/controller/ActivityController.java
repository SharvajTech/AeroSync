package com.aerosync.controller;

import com.aerosync.dto.propagation.PageDto;
import com.aerosync.events.OperationalEventDto;
import com.aerosync.propagation.DisruptionQueryService;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/activity?airport=BOM&page=0&size=25}: operator activity
 * (disruptions, propagation, proposals, decisions) visible at the user's
 * airports, newest first. The same events arrive live on
 * {@code /api/events/stream}.
 */
@RestController
public class ActivityController {

    private final DisruptionQueryService queries;

    public ActivityController(DisruptionQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/api/activity")
    public ResponseEntity<PageDto<OperationalEventDto>> activity(AuthenticatedUser user,
                                                                 @RequestParam(name = "airport", required = false) String airport,
                                                                 @RequestParam(name = "page", defaultValue = "0") int page,
                                                                 @RequestParam(name = "size", defaultValue = "25") int size) {
        AirportScope scope = user.scope().narrowTo(AirportScope.parseCsv(airport));
        return ResponseEntity.ok(queries.activity(user, scope, null, page, size));
    }
}
