# ADR 007: Webhook signing and timestamp tolerance

**Status:** accepted

## Decision
- Header: `Tally-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`.
- The timestamp is part of the signed payload, so it cannot be swapped. Receivers reject `|now − t| > 5 min`, which stops replays of captured requests.
- Receivers compare with a constant-time function (`MessageDigest.isEqual`).
- **Rotation:** `rotate_secret` makes a new secret and keeps the old one signing *alongside* it (a second `v1=`) until `expires_in`. Receivers can switch with zero downtime.
- Secrets are returned only at creation and rotation.

## Consequences
The scheme matches what developers already know from Stripe. `Signer.verify` is the reference receiver implementation used by the tests. Secrets are stored in plaintext because they are needed to sign; at real scale they would be encrypted with a KMS key.
