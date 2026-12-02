package sa.uet.digitalwallet_system.notification.api;

import java.util.List;

public record NotificationSlice(List<NotificationView> items, String nextCursor, boolean hasMore) {
    public NotificationSlice { items = List.copyOf(items); }
}
