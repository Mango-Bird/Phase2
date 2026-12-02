package sa.uet.digitalwallet_system.notification.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import sa.uet.digitalwallet_system.notification.api.NotificationFailure;

final class NotificationCursor {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static String encode(long actor, Instant createdAt, long id) {
        try {
            byte[] value = JSON.writeValueAsString(List.of(1, actor, createdAt.toString(), id))
                    .getBytes(StandardCharsets.UTF_8);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("cannot encode notification cursor", failure);
        }
    }

    static Position decode(String cursor, long actor) {
        try {
            if (cursor == null) return null;
            if (cursor.isEmpty() || cursor.length() > 1024) throw new IllegalArgumentException();
            byte[] bytes = Base64.getUrlDecoder().decode(cursor);
            if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(cursor)) throw new IllegalArgumentException();
            var node = JSON.readTree(bytes);
            if (!node.isArray() || node.size() != 4 || node.get(0).intValue() != 1
                    || node.get(1).longValue() != actor || !node.get(2).isTextual()
                    || !node.get(3).canConvertToLong() || node.get(3).longValue() <= 0) throw new IllegalArgumentException();
            return new Position(Instant.parse(node.get(2).textValue()), node.get(3).longValue());
        } catch (Exception failure) {
            throw new NotificationFailure("INVALID_CURSOR", "Invalid notification cursor");
        }
    }

    record Position(Instant createdAt, long id) { }
    private NotificationCursor() { }
}
