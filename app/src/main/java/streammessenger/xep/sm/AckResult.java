package streammessenger.xep.sm;

import java.util.List;
import java.util.Map;

public record AckResult(List<Long> dbSeqs, Map<String, Long> groupMax) {
    public static final AckResult EMPTY = new AckResult(List.of(), Map.of());
}