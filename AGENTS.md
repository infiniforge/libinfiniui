# libinfiniui development guidance

Read [README.md](README.md) and [the documentation index](docs/README.md)
before edits. This repository owns reusable library APIs, not an application.
Keep its standalone build independent of sibling apps and use only declared,
pinned dependencies. Preserve public contracts, source ownership and data-safety
limits; format recognition is not proof of complete decoding or runtime support.

Use supported adapters or build configuration for third-party integrations and
keep vendor checkouts unchanged. Hosts own application UI, permissions, lifecycle
and user data. File selection and chosen destinations in suite hosts belong to
libinfiniselect; do not add application-specific pickers to this library.

Document implemented behavior separately from plans and dated validation.
Update the local index with new guides. The generated ecosystem map comes from
[the central manifest](https://github.com/infiniforge/.github/blob/main/ecosystem.json);
regenerate it through that repository's tooling instead of editing it by hand.
Preserve the original-code license scope and bundled third-party notices.
