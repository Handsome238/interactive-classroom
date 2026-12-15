package edu.classroom.answer;

import edu.classroom.identity.CurrentUser;
import edu.classroom.question.RoundViews;
import edu.classroom.shared.api.ApiResponse;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/** API-31：教师读取本轮统计；minSeq 要求结果至少覆盖某个已提交的事件序号。 */
@RestController
@RequestMapping("/api/v1/rooms/{roomId}/rounds/{roundId}")
public class StatisticsController {
    private final CurrentUser current;
    private final StatisticsService statistics;

    public StatisticsController(CurrentUser current, StatisticsService statistics) {
        this.current = current; this.statistics = statistics;
    }

    @GetMapping("/statistics")
    public ApiResponse<RoundViews.Statistics> statistics(@PathVariable UUID roomId, @PathVariable UUID roundId,
            @RequestParam(required = false) @Size(max = 20) String minSeq) {
        return ApiResponse.ok(statistics.statistics(roomId, roundId, current.teacher(), minSeq));
    }
}
