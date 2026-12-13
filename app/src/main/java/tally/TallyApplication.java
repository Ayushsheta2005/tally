package tally;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import tally.jobs.Jobs;
import tally.ledger.LedgerVerifier;

import java.util.List;

/**
 * Entry point. With no arguments it runs the API server. Operational commands run the same
 * code without the web server:
 *
 * <pre>
 *   tally verify-ledger     re-derive every ledger invariant; exit 1 on any problem
 *   tally reconcile         settle stale processor attempts once
 *   tally webhooks-drain    send all due webhook deliveries once
 *   tally keys-reap         delete expired idempotency keys
 * </pre>
 */
@SpringBootApplication
@EnableConfigurationProperties(TallyProperties.class)
public class TallyApplication {

    public static void main(String[] args) {
        List<String> cmds = List.of("verify-ledger", "reconcile", "webhooks-drain", "keys-reap");
        if (args.length > 0 && cmds.contains(args[0])) {
            System.exit(runCommand(args));
        }
        SpringApplication.run(TallyApplication.class, args);
    }

    static int runCommand(String[] args) {
        SpringApplication app = new SpringApplication(TallyApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setLogStartupInfo(false);
        String[] springArgs = new String[]{"--tally.jobs-enabled=false", "--spring.main.banner-mode=off"};
        try (ConfigurableApplicationContext ctx = app.run(springArgs)) {
            switch (args[0]) {
                case "verify-ledger" -> {
                    List<String> problems = ctx.getBean(LedgerVerifier.class).verify();
                    if (problems.isEmpty()) {
                        System.out.println("ledger OK: all invariants hold");
                        return 0;
                    }
                    problems.forEach(p -> System.out.println("PROBLEM " + p));
                    return 1;
                }
                case "reconcile" -> System.out.println("reconciled " + ctx.getBean(Jobs.class).reconcile() + " attempts");
                case "webhooks-drain" -> {
                    int total = 0;
                    int n;
                    while ((n = ctx.getBean(tally.events.Dispatcher.class).runOnce()) > 0) total += n;
                    System.out.println("attempted " + total + " deliveries");
                }
                case "keys-reap" -> System.out.println("deleted " + ctx.getBean(Jobs.class).reapKeys() + " keys");
                default -> throw new IllegalArgumentException(args[0]);
            }
            return 0;
        }
    }
}
