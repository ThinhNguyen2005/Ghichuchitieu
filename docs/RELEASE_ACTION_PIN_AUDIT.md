# Release action pin follow-up (#117)

Baseline `c25fe9c`. [Successful #132 report](https://github.com/ThinhNguyen2005/Ghichuchitieu/actions/runs/52898846693), candidate merge tree `3df00124402c19bba27703ee7974f1a160298711`, contained 4 distinct mutable refs in the tag-only Android release job (the one job that writes repository contents and reads signing/service settings). Pin just those refs; no workflow trigger, steps, cache configuration, permissions, signing, APK gate, artifacts or publication commands change.

| Upstream tag | Verified actual commit of current tag | Action metadata name |
| --- | --- | --- |
| actions/checkout v7 | `3d3c42e5aac5ba805825da76410c181273ba90b1` | Checkout |
| actions/setup-java v6 | `d1374f8ac74474200d16ef8ecee22c7ae7a51880` | Setup Java JDK |
| gradle/actions v6 | `e8fca55a592a1b6a1217db26eec54c8faaf5aceb` | Setup Gradle (setup-gradle/action.yml) |
| actions/upload-artifact v7 | `cf430e030ddbb5b0abf93d22962f4752f3646cd9` | Upload a Build Artifact |

Evidence: `git ls-remote https://github.com/<owner>/<repo>.git refs/tags/<tag> refs/tags/<tag>^{}`; verify action.yml (or setup-gradle/action.yml) at that exact SHA in the original upstream repository. The annotated Gradle v6 tag object (34200a0...) is not a commit; use its dereferenced commit above. SHA pinned does not imply an audit of transitive tools or action implementation. Use a reviewed PR for future changes, not mutable refs; [GitHub action security recommendations](https://docs.github.com/en/actions/reference/security/secure-use).

Regular Android CI still has mutable refs (including emulator-runner) but is separately scoped `contents: read` and has no signing inputs. This action-only PR does not touch that workflow or #138. App dependencies/advisory handling are a separate follow-up.

The actual #132 report also recorded one deduplicated `UNREVIEWED_NON_MAVEN` buildscript repository class indicator; configured plugin repositories are Google, Maven Central and Gradle Plugin Portal, app dependency repositories Google/Maven Central, and no project repository was found. In an isolated Gradle 9.5.0 fixture with those same three plugin repositories, the three internal `org.gradle.plugin.use.internal.PluginArtifactRepository` objects are not `MavenArtifactRepository`, reproducing the classification. This is a plausible Gradle wrapper origin, **not proof of the actual class of the app report or of each downloaded artifact's origin**; retain the flag pending exact repo-type inspection of the app build. No new repository allowed or dependency verification metadata trusted by this change.

Validation: parse the workflow YAML before/after, ignore only each of the four reviewed refs, require semantic equality, and count full SHA refs; no release job run, signing credentials, release tag or publish. Ordinary PR Android CI may run; that does not test signing/release. Rollback: restore the previous reviewed version via PR (prefer a prior verified commit pin).
