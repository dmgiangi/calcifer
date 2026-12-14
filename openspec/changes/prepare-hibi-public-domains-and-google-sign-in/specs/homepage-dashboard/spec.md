# Spec Delta

## MODIFIED Requirements

### Requirement: Shared dashboard deployment

The system SHALL deploy Homepage in both `calcifer-cloud` and `calcifer-home` using a shared base and environment-specific overlays. Its only canonical hostname SHALL be `https://dashboard.calcifer.tech`; the public apex SHALL NOT serve the dashboard on either network.

#### Scenario: Dashboard is deployed in both clusters
- **WHEN** GitOps reconciles either cluster
- **THEN** Homepage uses the common catalog and cluster-specific ingress and valid TLS for `dashboard.calcifer.tech`

#### Scenario: LAN access uses the canonical hostname
- **WHEN** a client resolves `dashboard.calcifer.tech` on the Home LAN or on a public network
- **THEN** Home DNS resolves it to the Home cluster and public DNS resolves it to Cloud; LAN routing does not require Internet connectivity

### Requirement: OIDC-protected dashboard

The system SHALL retain native Homepage OIDC with `https://auth.calcifer.tech` and SHALL keep client/session secrets out of the public catalog ConfigMap. The Homepage client SHALL authorize the exact new HTTPS callback at `https://dashboard.calcifer.tech/api/auth/callback/homepage-oidc`. Once migration completes the previous apex callback SHALL no longer be registered for Homepage.

#### Scenario: Authenticated user opens the dashboard
- **WHEN** a user completes the OIDC authorization-code flow from the new dashboard hostname on either cluster
- **THEN** Homepage establishes an authenticated session on that hostname and renders the catalog

#### Scenario: Unauthenticated user opens the dashboard
- **WHEN** a user requests `https://dashboard.calcifer.tech` without a valid Homepage session
- **THEN** Homepage redirects the user to the Authorization Server for authentication, without exposing the dashboard catalog
