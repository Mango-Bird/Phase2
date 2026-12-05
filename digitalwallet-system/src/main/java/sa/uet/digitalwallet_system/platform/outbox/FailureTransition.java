package sa.uet.digitalwallet_system.platform.outbox;

enum FailureTransition { STALE, RETRY_SCHEDULED, DEAD }
