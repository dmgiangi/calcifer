# Calcifer public sites

## Purpose

Separate the public Calcifer Studio and Hibi websites from private infrastructure and publish accurate Hibi product and support information before distribution.

## Requirements

### Requirement: Calcifer Studio and Hibi have public canonical HTTPS sites

`https://calcifer.tech` SHALL serve a public Calcifer Studio page linking to Hibi. `https://hibi.calcifer.tech` SHALL serve a public Hibi page with a product description, a working support contact, and a public Hibi privacy notice linked from Android. The sites SHALL be reachable without login over valid HTTPS, SHALL NOT expose Homepage or internal service links, and SHALL NOT show an unavailable Play Store listing. The privacy notice SHALL reflect actual identity, shared data, hosting, retention and support practices rather than imply that account deletion or distribution is available before it is.

#### Scenario: A visitor opens the websites on or off the Home LAN
- **WHEN** a visitor on the Home LAN or the public Internet requests either site without credentials
- **THEN** the corresponding public page loads over HTTPS without redirecting to the private dashboard or sign-in

#### Scenario: A user opens the Hibi privacy notice
- **WHEN** a user follows the privacy link from Hibi Android or the Hibi site
- **THEN** the same public HTML notice loads without login and provides a real support contact

### Requirement: The app website and the Hibi API have disjoint public roles

The sole canonical API and catalog origin SHALL be `https://api.hibi.calcifer.tech`. The published catalog manifests, digest-addressed files, conditional reads and existing resource API namespaces SHALL remain available under that origin with their associated authorization rules. The Hibi website SHALL withdraw the legacy `/.well-known/assetlinks.json` when the browser callback is retired; no replacement association is required in this change. Neither host SHALL publish operational probes or the retired Calcifer browser callback. The website SHALL NOT proxy or redirect retired `/api/v1` requests after cutover.

#### Scenario: Catalog client revalidates on the new origin
- **WHEN** the new API origin receives a catalog manifest request and then a matching conditional request
- **THEN** the manifest and asset bytes match the published revision and the conditional response is a bodyless `304`

#### Scenario: A retired host or private path is requested
- **WHEN** a client requests the former API path on `hibi.calcifer.tech`, operational health on either host, the former browser callback, or the withdrawn legacy Android association
- **THEN** the request SHALL NOT be forwarded to Hibi or receive a successful public-page fallback
