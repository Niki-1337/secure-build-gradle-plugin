# Contributing

Contributions are welcome when they keep the project generic, reusable, and public-safe.

## Rules

- Keep documentation in English.
- Do not commit credentials, tokens, private URLs, or company-specific names.
- Keep examples generic and replace real domains with `example.com`.
- Prefer small focused pull requests.
- Include a short explanation of the use case and the expected behavior.

## Local Checks

Run the build:

```bash
./gradlew clean build
```

Run the hygiene search:

```bash
rg -n --hidden --glob '!**/.git/**' --glob '!**/build/**' --glob '!**/target/**' \
  -f /path/to/private-blocklist.txt
```

The search should return no private identifiers or secrets before publishing.
