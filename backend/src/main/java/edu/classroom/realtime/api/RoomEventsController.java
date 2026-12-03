package edu.classroom.realtime.api;

import edu.classroom.identity.CurrentUser;
import edu.classroom.realtime.application.EventCatchupService;
import edu.classroom.realtime.domain.EventCatchupQuery;
import edu.classroom.realtime.domain.EventPage;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/events")
public class RoomEventsController {
    private final CurrentUser current;
    private final EventCatchupService service;

    public RoomEventsController(CurrentUser current, EventCatchupService service) {
        this.current = current;
        this.service = service;
    }

    @GetMapping
    public ApiResponse<EventPage> events(@PathVariable String roomId,
                                         @RequestParam(required = false) String afterSeq,
                                         @RequestParam(required = false) String untilSeq,
                                         @RequestParam(required = false) String limit) {
        UUID room;
        try {
            room = UUID.fromString(roomId);
            if (!room.toString().equalsIgnoreCase(roomId)) {
                throw new IllegalArgumentException("Invalid room ID");
            }
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
        var query = EventCatchupQuery.parse(afterSeq, untilSeq, limit);
        return ApiResponse.ok(service.catchup(room, current.require(), query));
    }
}
