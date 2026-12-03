package sa.uet.digitalwallet_system.reconciliation.support;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import sa.uet.digitalwallet_system.DigitalwalletSystemApplication;
import sa.uet.digitalwallet_system.identity.api.RegisterUserInput;
import sa.uet.digitalwallet_system.onboarding.api.RegisterAccountApi;
import sa.uet.digitalwallet_system.payment.api.PaymentCommandApi;
import sa.uet.digitalwallet_system.payment.api.TopupInput;

/** Forked-JVM test launcher. Every business action resolves the production bean from a real Boot context. */
public final class ReconciliationScenarioProcess {
    private ReconciliationScenarioProcess() {}

    public static void main(String[] args) throws Exception {
        Path result = Path.of(args[0]);
        String action = args[1];
        int propertyStart = action.equals("onboard") ? 3 : 4;
        try (var context = new SpringApplicationBuilder(DigitalwalletSystemApplication.class)
                .web(WebApplicationType.NONE)
                .run(Arrays.copyOfRange(args, propertyStart, args.length))) {
            if (action.equals("onboard")) {
                String suffix = args[2];
                var account = context.getBean(RegisterAccountApi.class).register(new RegisterUserInput(
                        "c10_" + suffix, "C10-review-password-123!", "C10 " + suffix, suffix + "@c10.test"));
                Files.writeString(result, account.user().id() + "," + account.wallet().id());
            } else if (action.equals("topup")) {
                long actor = Long.parseLong(args[2]);
                long bank = Long.parseLong(args[3]);
                var receipt = context.getBean(PaymentCommandApi.class).topup(actor, UUID.randomUUID().toString(),
                        new TopupInput(bank, 25, "C10 timezone membership"));
                Files.writeString(result, receipt.referenceCode().toString());
            } else {
                throw new IllegalArgumentException("Unknown scenario action " + action);
            }
        }
    }
}
