# Security Policy

Tessellate is built to be a reasonably secure voxel sandbox. We'd prefer it to stay that way.

Security vulnerabilities are appreciated when responsibly reported. Accidentally discovering that a mod can access things it shouldn't is considerably less appreciated.

Also, Remote Code Execution is not a feature request.

## Supported Versions

Security fixes are primarily developed against the latest version of Tessellate.

Older releases may not receive security updates. If you're running an older version, consider updating before reporting an issue.

## Reporting a Vulnerability

**Please do not publish unpatched vulnerabilities in the public issue tracker.**

Use [GitHub Private Vulnerability Reporting](https://github.com/TessellateEngine/Tessellate/security/advisories/new) to send a private report.

If private reporting is unavailable, contact the project maintainer privately through Discord: `@alert_bake`.

Please include:

- A description of the vulnerability.
- The affected Tessellate version or commit.
- Steps to reproduce the issue.
- Its potential impact.
- Relevant logs or supporting information.

Please do not include passwords, private keys, personal information, or other sensitive data.

The maintainer will investigate the report and determine an appropriate fix or mitigation. Please allow time for investigation before publicly disclosing an unpatched vulnerability.

## What Counts as a Security Issue?

Tessellate has several systems that deserve particular attention.

### Modding and Script Execution

Tessellate uses a restricted modding environment. Scripts are isolated, exposed functionality is intentionally limited, and execution is subject to instruction limits.

Potential vulnerabilities include:

- Sandbox escapes.
- Unauthorized access to Java or Android functionality.
- Bypassing mod permissions or user consent.
- Resource exhaustion or denial of service.
- Malicious package loading.
- Exploitation of mod dependencies.

A mod should not be able to become the engine's landlord.

### Mod Packages

Mod packages are subject to validation and restrictions.

Potential vulnerabilities include:

- Path traversal.
- Malicious archive contents.
- Bypassing package validation.
- Unexpected file access.
- Dependency resolution abuse.
- Corrupted or malicious metadata.

A ZIP file is not automatically trustworthy because it contains a manifest.

### World Storage

Tessellate uses custom world persistence and storage systems.

Potential vulnerabilities include:

- Unauthorized world access.
- Data corruption.
- Malicious save data.
- Unsafe deserialization.
- Improper handling of corrupted files.
- Storage exhaustion.

Your world should not need a security incident report.

### Networking

Networking and multiplayer functionality may introduce additional security concerns.

Potential vulnerabilities include:

- Unauthorized access to server functionality.
- Malformed network data.
- Resource exhaustion.
- Permission bypasses.
- Exposure of private information.

### Dependencies and External Components

Vulnerabilities in third-party dependencies, native libraries, or platform integrations may also affect Tessellate.

Please report vulnerabilities that meaningfully affect Tessellate, even when the original issue exists in an external component.

## Player Safety

Security isn't limited to arbitrary code execution.

A mod can have no known exploits, remain inside its sandbox, and still create an unsafe experience.

Examples include:

- Excessive or unexpected audio volume.
- Intense flashing lights.
- Unavoidable visual effects.
- Disruptive animations.
- Other potentially harmful experiences.

A mod doesn't need filesystem access to make someone's experience miserable.

Mods should disclose potentially harmful effects before exposing players to them. Players should prefer mods reviewed and approved by a Tessellate developer or a sufficiently capable AI reviewer.

AI-assisted reviews can miss things. Approval is not a guarantee of safety, and updates may introduce new problems. Approval applies to the reviewed version, not every future release.

### Accessibility

Accessibility is encouraged, but warnings and accommodations are not the same thing.

| Mod behavior | Safe | A11y |
|---|:---:|:---:|
| Warns about flashing lights | ✓ | ✗ |
| Provides flashing reduction | ✓ | ✓ |
| Provides animation speed controls | ✓ | ✓ |
| Has potentially harmful flashing without warning | ✗ | ✗ |

A mod can be Safe without being A11y. Warnings help players make informed decisions; accommodations give them ways to change the experience.

Tessellate may introduce formal safety and accessibility certifications as the modding ecosystem develops. There is no need to build an entire certification department before we have enough mods to certify.

### Hall of Fame

The Hall of Fame is intended for exceptional contributions to Tessellate.

Some optimization mods may eventually graduate into the game itself. Their authors get recognition, their optimizations become native functionality, and the original mod becomes unnecessary.

This is an honorary recognition, not a security certification.

## Responsible Disclosure

Please give the project maintainer a reasonable opportunity to investigate and address reported vulnerabilities.

Depending on severity, the response may include:

- A security fix.
- A mitigation or workaround.
- A mod or dependency restriction.
- A warning to affected users.
- A security advisory.

Not every report will result in a code change. Some issues may be invalid, already fixed, or outside the project's control.

## Bug Reports Are Not Security Reports

Ordinary bugs, crashes, feature requests, and performance issues belong in the [GitHub issue tracker](https://github.com/TessellateEngine/Tessellate/issues).

Please do not use public issues to disclose exploitable vulnerabilities.

## Rewards

Tessellate currently does not offer a formal bug bounty program.

Security reports are still appreciated. Preventing a security incident is already a fairly respectable contribution.

---

**Build things. Secure them. Don't accidentally give Herobrine access to everyone's files.**
