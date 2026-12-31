package com.openfashion.ledgerservice.service.imp;

import com.openfashion.ledgerservice.core.util.MoneyUtil;
import com.openfashion.ledgerservice.model.Account;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Reads the balance a payment would be checked against: the persisted snapshot plus the changes accepted but not yet
 * flushed to Postgres, the same sum {@code LEDGER_SCRIPT} uses for its insufficient-funds check.
 */
@Component
public class RedisBalanceReader {

    /**
     * One script, because a flush moves money from the pending delta to the snapshot: two separate reads could see it
     * in both places or in neither.
     *
     * <p>Accounts are copied to Redis at ledger startup only, so one created later is seeded here the same way. The
     * values are returned as strings and added in Java: Lua numbers are doubles and would lose precision.
     */
    private static final RedisScript<List<String>> READ_BALANCE_SCRIPT = readBalanceScript("""
            -- KEYS[1]: DB_SNAPSHOT_KEY, KEYS[2]: PENDING_DELTA_KEY
            -- ARGV: account ID and balance in Postgres, repeated per account
            -- Returns: snapshot and pending delta, repeated per account
            local result = {}
            for i = 1, #ARGV, 2 do
                redis.call('HSETNX', KEYS[1], ARGV[i], ARGV[i + 1])
                result[#result + 1] = redis.call('HGET', KEYS[1], ARGV[i])
                result[#result + 1] = redis.call('HGET', KEYS[2], ARGV[i]) or '0'
            end
            return result
            """);

    private final RedisTemplate<String, String> balanceReadTemplate;

    public RedisBalanceReader(@Qualifier("balanceReadTemplate") RedisTemplate<String, String> balanceReadTemplate) {
        this.balanceReadTemplate = balanceReadTemplate;
    }

    /** @return the current balance of each given account, by account id */
    public Map<UUID, BigDecimal> read(List<Account> accounts) {
        Object[] idsAndBalances = accounts.stream()
                .flatMap(account -> Stream.of(account.getId().toString(), account.getBalance().toPlainString()))
                .toArray();

        List<String> parts = balanceReadTemplate.execute(
                READ_BALANCE_SCRIPT,
                List.of(RedisServiceImp.DB_SNAPSHOT_KEY, RedisServiceImp.PENDING_DELTA_KEY),
                idsAndBalances
        );

        Map<UUID, BigDecimal> balances = new HashMap<>();
        for (int i = 0; i < accounts.size(); i++) {
            BigDecimal snapshot = new BigDecimal(parts.get(2 * i));
            BigDecimal pendingDelta = new BigDecimal(parts.get(2 * i + 1));
            balances.put(accounts.get(i).getId(), MoneyUtil.format(snapshot.add(pendingDelta)));
        }

        return balances;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static RedisScript<List<String>> readBalanceScript(String script) {
        return new DefaultRedisScript(script, List.class);
    }

}
