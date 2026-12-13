package tally.api;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tally.TallyProperties;
import tally.core.ApiException;
import tally.core.Ids;
import tally.core.Json;
import tally.core.Money;
import tally.core.Params;
import tally.events.WebhookEndpoints;
import tally.idem.ApiResponse;
import tally.idem.IdemContext;
import tally.idem.IdempotencyRunner;
import tally.ledger.AccountKind;
import tally.ledger.Accounts;
import tally.ledger.LedgerVerifier;
import tally.payments.MoneyMovement;
import tally.payments.PaymentService;
import tally.payments.Repo;

import java.util.List;
import java.util.function.Function;

/**
 * The public HTTP API. Every POST goes through the idempotency runner; GETs read directly.
 * Responses are JSON with Stripe-style error objects.
 */
@RestController
public class ApiController {
    private final Auth auth;
    private final IdempotencyRunner runner;
    private final PaymentService payments;
    private final MoneyMovement money;
    private final WebhookEndpoints webhooks;
    private final Repo repo;
    private final Lists lists;
    private final Accounts accounts;
    private final LedgerVerifier verifier;
    private final JdbcTemplate jdbc;
    private final TallyProperties props;

    public ApiController(Auth auth, IdempotencyRunner runner, PaymentService payments, MoneyMovement money,
                         WebhookEndpoints webhooks, Repo repo, Lists lists, Accounts accounts, LedgerVerifier verifier,
                         JdbcTemplate jdbc, TallyProperties props) {
        this.auth = auth;
        this.runner = runner;
        this.payments = payments;
        this.money = money;
        this.webhooks = webhooks;
        this.repo = repo;
        this.lists = lists;
        this.accounts = accounts;
        this.verifier = verifier;
        this.jdbc = jdbc;
        this.props = props;
    }

    // ------------------------------------------------------------------ plumbing

    private ResponseEntity<String> respond(ApiResponse r) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Tally-Version", props.getApiVersion());
        h.set("Request-Id", Ids.next("req"));
        if (r.status() == 429) h.set("Retry-After", "1");
        return new ResponseEntity<>(r.body(), h, r.status());
    }

    private Auth.Principal principal(HttpServletRequest req) {
        String v = req.getHeader("Tally-Version");
        if (v != null && !v.equals(props.getApiVersion())) {
            throw ApiException.invalid("api_version_invalid", "Unknown Tally-Version '" + v + "'.", null);
        }
        return auth.authenticate(req);
    }

    /** Runs a mutating merchant request through the idempotency layer. */
    private ResponseEntity<String> post(HttpServletRequest req, String body, String endpoint, List<String> points,
                                        Function<Ctx, ApiResponse> handler) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return idem(p, req, body, endpoint, points, handler);
    }

    private ResponseEntity<String> idem(Auth.Principal p, HttpServletRequest req, String body, String endpoint,
                                        List<String> points, Function<Ctx, ApiResponse> handler) {
        ObjectNode json = Json.parseBody(body);
        var r = new IdempotencyRunner.Request(p.apiKeyId(), endpoint, req.getHeader("Idempotency-Key"),
                req.getMethod(), req.getRequestURI(), json);
        return respond(runner.run(r, points, ctx -> handler.apply(new Ctx(p.merchantId(), new Params(json), ctx))));
    }

    private record Ctx(String merchant, Params params, IdemContext idem) {}

    private ResponseEntity<String> ok(ObjectNode n) {
        return respond(ApiResponse.ok(n));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<String> apiError(ApiException e) {
        return respond(ApiResponse.error(e));
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    ResponseEntity<String> methodNotAllowed(Exception e) {
        return respond(ApiResponse.error(new ApiException(405, "invalid_request_error", "method_not_allowed",
                e.getMessage(), null, null, null)));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<String> unexpected(Exception e) {
        org.slf4j.LoggerFactory.getLogger(ApiController.class).error("unhandled", e);
        return respond(ApiResponse.internal("internal_error", "An internal error occurred.", 500));
    }

    // ------------------------------------------------------------------ admin

    @PostMapping("/v1/merchants")
    ResponseEntity<String> createMerchant(HttpServletRequest req, @RequestBody(required = false) String body) {
        Auth.Principal p = Auth.requireAdmin(principal(req));
        return idem(p, req, body, "merchants.create", List.of(), c -> {
            String name = c.params().requireString("name");
            return c.idem().finish(() -> {
                String id = Ids.next("mer");
                jdbc.update("insert into merchants (id, name) values (?, ?)", id, name);
                accounts.createMerchantAccounts(id);
                ObjectNode n = Json.object().put("id", id).put("object", "merchant").put("name", name)
                        .put("api_key", auth.createMerchantKey(id));
                return ApiResponse.ok(n);
            });
        });
    }

    @GetMapping("/v1/admin/ledger/verify")
    ResponseEntity<String> verify(HttpServletRequest req) {
        Auth.requireAdmin(principal(req));
        List<String> problems = verifier.verify();
        ObjectNode n = Json.object().put("object", "ledger_verification").put("ok", problems.isEmpty());
        ArrayNode arr = n.putArray("problems");
        problems.forEach(arr::add);
        return ok(n);
    }

    @GetMapping("/v1/admin/balances")
    ResponseEntity<String> platformBalances(HttpServletRequest req) {
        Auth.requireAdmin(principal(req));
        ObjectNode n = Json.object().put("object", "platform_balances");
        for (String cur : Money.CURRENCIES) {
            ObjectNode c = n.putObject(cur);
            for (AccountKind k : AccountKind.values()) {
                if (!k.merchantOwned) c.put(k.dbName, accounts.platformBalance(k, cur));
            }
        }
        return ok(n);
    }

    // ------------------------------------------------------------------ payment intents

    @PostMapping("/v1/payment_intents")
    ResponseEntity<String> createPi(HttpServletRequest req, @RequestBody(required = false) String body) {
        return post(req, body, "payment_intents.create", PaymentService.CREATE_POINTS,
                c -> payments.create(c.merchant(), c.params(), c.idem()));
    }

    @PostMapping("/v1/payment_intents/{id}/confirm")
    ResponseEntity<String> confirmPi(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String body) {
        return post(req, body, "payment_intents.confirm", PaymentService.ATTEMPT_POINTS,
                c -> payments.confirm(c.merchant(), id, c.params(), c.idem()));
    }

    @PostMapping("/v1/payment_intents/{id}/capture")
    ResponseEntity<String> capturePi(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String body) {
        return post(req, body, "payment_intents.capture", PaymentService.ATTEMPT_POINTS,
                c -> payments.capture(c.merchant(), id, c.params(), c.idem()));
    }

    @PostMapping("/v1/payment_intents/{id}/cancel")
    ResponseEntity<String> cancelPi(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String body) {
        return post(req, body, "payment_intents.cancel", List.of(), c -> payments.cancel(c.merchant(), id, c.idem()));
    }

    @GetMapping("/v1/payment_intents/{id}")
    ResponseEntity<String> getPi(HttpServletRequest req, @PathVariable String id) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(Repo.view(repo.pi(p.merchantId(), id)));
    }

    @GetMapping("/v1/payment_intents")
    ResponseEntity<String> listPi(HttpServletRequest req, @RequestParam(required = false) String limit,
                                  @RequestParam(name = "starting_after", required = false) String after,
                                  @RequestParam(name = "ending_before", required = false) String before,
                                  @RequestParam(required = false) String status) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(lists.page("payment_intents", p.merchantId(), limit, after, before,
                status == null ? null : "status = ?", status == null ? List.of() : List.of(status),
                Repo.PI, Repo::view, "/v1/payment_intents"));
    }

    // ------------------------------------------------------------------ refunds

    @PostMapping("/v1/refunds")
    ResponseEntity<String> createRefund(HttpServletRequest req, @RequestBody(required = false) String body) {
        return post(req, body, "refunds.create", PaymentService.REFUND_POINTS, c -> payments.refund(c.merchant(), c.params(), c.idem()));
    }

    @GetMapping("/v1/refunds/{id}")
    ResponseEntity<String> getRefund(HttpServletRequest req, @PathVariable String id) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(Repo.view(repo.refund(p.merchantId(), id)));
    }

    @GetMapping("/v1/refunds")
    ResponseEntity<String> listRefunds(HttpServletRequest req, @RequestParam(required = false) String limit,
                                       @RequestParam(name = "starting_after", required = false) String after,
                                       @RequestParam(name = "ending_before", required = false) String before,
                                       @RequestParam(name = "payment_intent", required = false) String pi) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(lists.page("refunds", p.merchantId(), limit, after, before,
                pi == null ? null : "payment_intent_id = ?", pi == null ? List.of() : List.of(pi),
                Repo.REFUND, Repo::view, "/v1/refunds"));
    }

    // ------------------------------------------------------------------ transfers, payouts, balance

    @PostMapping("/v1/transfers")
    ResponseEntity<String> createTransfer(HttpServletRequest req, @RequestBody(required = false) String body) {
        return post(req, body, "transfers.create", List.of(), c -> money.transfer(c.merchant(), c.params(), c.idem()));
    }

    @GetMapping("/v1/transfers/{id}")
    ResponseEntity<String> getTransfer(HttpServletRequest req, @PathVariable String id) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        ObjectNode t = jdbc.query("select id from transfers where id = ? and (merchant_id = ? or destination_merchant = ?)",
                rs -> rs.next() ? money.transferView(rs.getString(1)) : null, id, p.merchantId(), p.merchantId());
        if (t == null) throw ApiException.notFound("transfer", id);
        return ok(t);
    }

    @PostMapping("/v1/payouts")
    ResponseEntity<String> createPayout(HttpServletRequest req, @RequestBody(required = false) String body) {
        return post(req, body, "payouts.create", List.of(), c -> money.payout(c.merchant(), c.params(), c.idem()));
    }

    @GetMapping("/v1/payouts/{id}")
    ResponseEntity<String> getPayout(HttpServletRequest req, @PathVariable String id) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(Repo.view(repo.payout(p.merchantId(), id)));
    }

    @GetMapping("/v1/payouts")
    ResponseEntity<String> listPayouts(HttpServletRequest req, @RequestParam(required = false) String limit,
                                       @RequestParam(name = "starting_after", required = false) String after,
                                       @RequestParam(name = "ending_before", required = false) String before) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(lists.page("payouts", p.merchantId(), limit, after, before, null, List.of(),
                Repo.PAYOUT, Repo::view, "/v1/payouts"));
    }

    @GetMapping("/v1/balance")
    ResponseEntity<String> balance(HttpServletRequest req) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        List<String> curs = jdbc.queryForList(
                "select distinct currency from accounts where owner_type = 'merchant' and owner_id = ? order by currency",
                String.class, p.merchantId());
        return ok(PaymentService.balanceView(accounts, p.merchantId(), curs));
    }

    // ------------------------------------------------------------------ events & webhooks

    @GetMapping("/v1/events/{id}")
    ResponseEntity<String> getEvent(HttpServletRequest req, @PathVariable String id) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        String payload = jdbc.query("select payload from events where id = ? and merchant_id = ?",
                rs -> rs.next() ? rs.getString(1) : null, id, p.merchantId());
        if (payload == null) throw ApiException.notFound("event", id);
        return ok(Json.parse(payload));
    }

    @GetMapping("/v1/events")
    ResponseEntity<String> listEvents(HttpServletRequest req, @RequestParam(required = false) String limit,
                                      @RequestParam(name = "starting_after", required = false) String after,
                                      @RequestParam(name = "ending_before", required = false) String before,
                                      @RequestParam(required = false) String type) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(lists.page("events", p.merchantId(), limit, after, before,
                type == null ? null : "type = ?", type == null ? List.of() : List.of(type),
                (rs, i) -> rs.getString("payload"), Json::parse, "/v1/events"));
    }

    @PostMapping("/v1/webhook_endpoints")
    ResponseEntity<String> createEndpoint(HttpServletRequest req, @RequestBody(required = false) String body) {
        return post(req, body, "webhook_endpoints.create", List.of(), c -> webhooks.create(c.merchant(), c.params(), c.idem()));
    }

    @PostMapping("/v1/webhook_endpoints/{id}")
    ResponseEntity<String> updateEndpoint(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String body) {
        return post(req, body, "webhook_endpoints.update", List.of(), c -> webhooks.update(c.merchant(), id, c.params(), c.idem()));
    }

    @PostMapping("/v1/webhook_endpoints/{id}/rotate_secret")
    ResponseEntity<String> rotate(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String body) {
        return post(req, body, "webhook_endpoints.rotate", List.of(), c -> webhooks.rotate(c.merchant(), id, c.params(), c.idem()));
    }

    @PostMapping("/v1/webhook_endpoints/{id}/replay")
    ResponseEntity<String> replay(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String body) {
        return post(req, body, "webhook_endpoints.replay", List.of(), c -> webhooks.replay(c.merchant(), id, c.params(), c.idem()));
    }

    @GetMapping("/v1/webhook_endpoints")
    ResponseEntity<String> listEndpoints(HttpServletRequest req, @RequestParam(required = false) String limit,
                                         @RequestParam(name = "starting_after", required = false) String after,
                                         @RequestParam(name = "ending_before", required = false) String before) {
        Auth.Principal p = Auth.requireMerchant(principal(req));
        return ok(lists.page("webhook_endpoints", p.merchantId(), limit, after, before, null, List.of(),
                WebhookEndpoints.MAPPER, WebhookEndpoints::view, "/v1/webhook_endpoints"));
    }
}
