# Freeway 2.0.3 Release Notes

> Version: 2.0.3 (2026-12-05) | Highlight: **44 correctness fixes across commons, DB, flow, HTTP, cloud and RPC, plus the Jeno 0.3.12 toolchain.**

2.0.3 is a correctness release. It fixes caller-visible defects in type
conversion and validation, database column/type mapping, nested flow state,
event matching, SQL batches and builders, HTTP validators and static ranges,
discovery/load balancing, object storage and typed RPC. The build moved to
Jeno 0.3.12, and the reactor is now built by Jeno with Maven kept as the
compatibility and release build.

## Highlights

### Commons (`3944c489`, merge `d7ad4c6d`)

Parameterized `Optional` elements are coerced to their declared type; missing
optional record fields become empty; custom container interfaces without an
assignable implementation are rejected; converted map keys cannot silently
collide; `getBigDecimal` accepts the same padded input as typed conversion;
malformed UTF-8 is rejected instead of replaced; `File`/`Date` round-trip;
floating-point `Long` boundaries use the exact value; null stays outside custom
coercion rules; `BeanValidator` skips unconstrained getters and recognizes
Unicode blanks; `Maps.flatten` keeps an empty root segment.

### Database, flow, IoC and configuration (`ac1b17c3`, `1408511f`, `437f6a4c`, merge `6a42ca0e`)

38-digit `BigInteger` keys map to `DECIMAL(38,0)`; `char`/`Character` map to
`CHAR(1)`; explicit enum literals keep their case; SQLite rejects generated
columns that are not the single primary key; `@Column` names are trimmed
consistently; exact-case columns preserve SQL NULL; nested flow runs keep
separate contexts; branch edits through `data()` write back; merge checks see
grandparent values; inline conditions disambiguate parallel graph edges;
`links: null` is rejected; environment aliases that collapse to one key are
reported; array events reach assignable array subscribers.

### SQL, HTTP, cloud and RPC (`b51768c6`, merge `c80b060a`)

Every named batch row is validated and generated keys retain their JDBC type
(including UUID); JOIN values accept SQL NULL; returned argument arrays are
independent; unfinished JOINs fail for driver rendering; HTTP dates use a
two-digit day and update atomically; every `If-None-Match` field line is
checked; `If-Range` requires an exact date; byte-range units are
case-insensitive; load balancing rotates per service; configured URI escapes
survive; Unix object keys keep backslashes; typed RPC proxies preserve generic
results and varargs.

### Empty-file suffix ranges (`9f3e29b0`)

A non-zero suffix-byte-range on an empty representation is unsatisfiable per
RFC 7233 and now returns 416 with `Content-Range: bytes */0`, instead of an
inverted range or an ignored Range.

### Build

Jeno 0.3.12 is the primary build and release toolchain. The seven core modules
carry `jeno.toml`/`jeno.lock` (lockfile v4); `./build.sh` seeds `vendor/` for a
cold clone. Maven remains the compatibility build and the Maven Central release
path.

## Compatibility

- Malformed UTF-8 in stream input is rejected instead of being replaced.
- A graph document with `links: null` is rejected; an empty array remains valid.
- `@NotBlank` now treats Unicode whitespace (for example U+3000) as blank.
- SQL batches validate every named row before executing, so a later row missing
  a parameter fails before any row is written.
- HTTP suffix ranges on empty files return 416 instead of 200.
- `Fleet`/`Consul` etc. are in freeway-ext and follow core's 2.0.3 train.

## Verification

- Maven reactor (`mvn -o verify -Dgpg.skip=true`): **2,731 tests, 0 failures**.
- Jeno cascade (`./build.sh`): **2,730 tests, 0 failures** across the seven
  modules (commons 526, ioc 345, boot 150, http 556, db 562, flow 152, cloud 439).
- The three correctness PRs were verified independently before merge: #7 2,699,
  #8 2,700, #9 2,703 tests, 0 failures each.
