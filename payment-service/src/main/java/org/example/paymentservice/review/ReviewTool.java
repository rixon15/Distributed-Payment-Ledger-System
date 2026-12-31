package org.example.paymentservice.review;

import org.example.paymentservice.core.exception.PaymentNotFoundException;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentReview;
import org.example.paymentservice.model.ReviewAction;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.implementation.OutboxServiceImp;
import org.example.paymentservice.service.recovery.RecoveryProperties;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.Banner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.io.PrintStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Command line for payments that need a person: {@code java -jar payment-service.jar review <command>}.
 *
 * <p>It starts only what it needs to reach the database. There is no port, Kafka consumer or scheduler, so it can run
 * next to the service, and whoever may use it is whoever has the database password.
 */
public final class ReviewTool {

    private static final String USAGE = """
            review list                       payments waiting for a decision
            review show <id>                  one payment and what was decided about it
            review retry <id>   <options>     let it go on by itself, for another round of attempts
            review approve <id> <options>     let it through; if the bank was silent: the bank HAS moved the money
            review reject <id>  <options>     end it; if the bank was silent: the bank has NOT moved the money

            Options: --by=<your name> "--note=<why>" and, if the bank was silent, --bank-ref=<reference of its answer>
            """;

    private ReviewTool() {
    }

    /** @return the exit code: 0 done, 1 refused, 2 wrong usage */
    public static int run(String[] args, PrintStream out, String... settings) {
        ApplicationArguments arguments = new DefaultApplicationArguments(args);
        List<String> words = arguments.getNonOptionArgs();
        String command = words.isEmpty() ? "" : words.getFirst();

        if (!List.of("list", "show", "retry", "approve", "reject").contains(command)
                || words.size() != (command.equals("list") ? 1 : 2)) {
            out.print(USAGE);
            return 2;
        }

        try (var context = new SpringApplicationBuilder(Context.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                .run(withOwnSettings(settings))) {
            PaymentReviewService reviews = context.getBean(PaymentReviewService.class);

            if (command.equals("list")) {
                list(reviews, context.getBean(RecoveryProperties.class), out);
                return 0;
            }

            UUID id = UUID.fromString(words.get(1));
            if (!command.equals("show")) {
                reviews.decide(id, new PaymentReviewService.Decision(ReviewAction.valueOf(command.toUpperCase()),
                        option(arguments, "by"), option(arguments, "note"), option(arguments, "bank-ref")));
            }
            show(reviews, id, out);
            return 0;
        } catch (IllegalArgumentException | IllegalStateException | PaymentNotFoundException e) {
            out.println("Refused: " + e.getMessage());
            return 1;
        } catch (OptimisticLockingFailureException _) {
            out.println("Refused: the payment changed in the meantime. Look at it again.");
            return 1;
        }
    }

    private static void list(PaymentReviewService reviews, RecoveryProperties properties, PrintStream out) {
        List<Payment> waiting = reviews.waiting();
        out.println(waiting.size() + " waiting for a decision");
        waiting.forEach(payment -> out.println("  " + summary(payment)));

        List<Payment> noAnswer = reviews.withoutLedgerAnswer(LocalDateTime.now().minus(properties.alertAfter()));
        if (!noAnswer.isEmpty()) {
            out.println(noAnswer.size() + " without an answer from the ledger. Look into the ledger's log and DLQ");
            noAnswer.forEach(payment -> out.println("  " + summary(payment)));
        }
    }

    private static void show(PaymentReviewService reviews, UUID id, PrintStream out) {
        Payment payment = reviews.find(id);
        out.println(summary(payment));
        out.println("  user " + payment.getUserId() + ", receiver " + payment.getReceiverId());
        out.println("  bank asked: " + payment.isBankStepStarted() + ", bank reference: " + payment.getExternalTransactionId()
                + ", recovery attempts: " + payment.getRecoveryAttempts());
        out.println("  details: " + payment.getErrorMessage());

        for (PaymentReview review : reviews.history(id)) {
            out.println("  " + review.getCreatedAt() + " " + review.getOperator() + ": " + review.getAction() + " ("
                    + review.getReason() + "), " + review.getStatusBefore() + " -> " + review.getStatusAfter()
                    + ", bank reference: " + review.getBankReference() + ", note: " + review.getNote());
        }
    }

    private static String summary(Payment payment) {
        return payment.getId() + "  " + payment.getType() + "  " + payment.getAmount().toPlainString() + " "
                + payment.getCurrency() + "  " + payment.getStatus()
                + (payment.getReviewReason() == null ? "" : "/" + payment.getReviewReason())
                + "  created " + payment.getCreatedAt();
    }

    private static String option(ApplicationArguments arguments, String name) {
        List<String> values = arguments.getOptionValues(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static String[] withOwnSettings(String[] settings) {
        List<String> all = new ArrayList<>(List.of(
                "--logging.level.root=WARN",
                "--logging.level.org.hibernate.orm.deprecation=ERROR",
                "--spring.datasource.hikari.maximum-pool-size=1",
                "--spring.datasource.hikari.minimum-idle=0"));
        all.addAll(List.of(settings));
        return all.toArray(String[]::new);
    }

    /** Not a {@code @Configuration}, or the service's own component scan would find it. */
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class, JacksonAutoConfiguration.class,
            DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            TransactionAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class
    })
    @EntityScan(basePackageClasses = Payment.class)
    @EnableJpaRepositories(basePackageClasses = PaymentRepository.class)
    @EnableConfigurationProperties(RecoveryProperties.class)
    @Import({PaymentReviewService.class, OutboxServiceImp.class})
    static class Context {
    }
}
