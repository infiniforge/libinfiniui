# libinfiniui development guidance

Read [README.md](README.md) and [the local documentation index](docs/README.md)
before editing. This is a reusable library, not an application. Use declared,
pinned dependencies and preserve its independent build and public contracts.
Hosts own application UI, permissions, lifecycle and user data. Suite file
selection, URI grants and chosen destinations belong to libinfiniselect.

Extend third-party libraries through supported public APIs and owner-side build
configuration; preserve vendor checkouts and notices. Keep implemented behavior,
format limits, plans and dated validation distinct. This checkout's source
revision governs its APIs; the generated ecosystem map is a suite-wide reference,
not proof that an older pin contains newer features. Update that map through
[the central generator](https://github.com/infiniforge/.github/blob/main/scripts/ecosystem.py).
