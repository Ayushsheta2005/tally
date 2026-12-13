package tally.db;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * Explicit transaction boundaries. Code that needs a transaction says so with
 * {@code tx.run(...)} at the call site instead of relying on annotations deep in the stack.
 */
@Component
public class Tx {
    private final TransactionTemplate required;
    private final TransactionTemplate requiresNew;

    public Tx(PlatformTransactionManager tm) {
        this.required = new TransactionTemplate(tm);
        this.required.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.requiresNew = new TransactionTemplate(tm);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNew.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public <T> T run(Supplier<T> work) {
        return required.execute(status -> work.get());
    }

    public void runVoid(Runnable work) {
        required.executeWithoutResult(status -> work.run());
    }

    /** A separate, independent transaction (commits even if the caller's later rolls back). */
    public <T> T runNew(Supplier<T> work) {
        return requiresNew.execute(status -> work.get());
    }
}
