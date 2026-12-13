# ADR 003: Plain JDBC over JPA

**Status:** accepted

## Context
The correctness of this service depends on exactly which rows are locked, in what order, in which transaction, and on SQL features such as `FOR UPDATE SKIP LOCKED`, `ON CONFLICT DO NOTHING`, advisory locks and deferred constraint triggers.

## Decision
Use Spring's `JdbcTemplate` with explicit transactions (`Tx.run`), not JPA/Hibernate.

## Consequences
- Every statement is visible in the code. Lock order (intent, then attempt, then accounts in ascending id) is reviewable line by line.
- No dirty checking, lazy loading or flush ordering to reason about. An update happens exactly where it is written.
- More boilerplate: row mappers and hand-written views. jOOQ would add type safety and was considered. It is not used, to keep dependencies small; the queries are simple enough without it.
