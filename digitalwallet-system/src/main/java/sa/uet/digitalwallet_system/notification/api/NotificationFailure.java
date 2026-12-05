package sa.uet.digitalwallet_system.notification.api;

import sa.uet.digitalwallet_system.platform.api.error.ModuleFailure;

public final class NotificationFailure extends ModuleFailure {
    public NotificationFailure(String code, String message) {
        super(Kind.INVALID_STATE, code, message, false);
    }
}
