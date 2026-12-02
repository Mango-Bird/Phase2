package sa.uet.digitalwallet_system.notification.api;

public record InboxQuery(String cursor, Integer limit) {
    public int effectiveLimit() {
        int value = limit == null ? 20 : limit;
        if (value < 1 || value > 100) throw new IllegalArgumentException("notification limit must be between 1 and 100");
        return value;
    }
}
