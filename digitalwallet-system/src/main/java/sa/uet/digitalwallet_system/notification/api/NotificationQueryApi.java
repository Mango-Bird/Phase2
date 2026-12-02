package sa.uet.digitalwallet_system.notification.api;

public interface NotificationQueryApi {
    NotificationSlice inbox(long actorUserId, InboxQuery query);
}
