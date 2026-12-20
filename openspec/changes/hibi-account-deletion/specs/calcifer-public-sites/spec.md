# Spec Delta

## MODIFIED Requirements

### Requirement: Calcifer Studio and Hibi have public canonical HTTPS sites

`https://calcifer.tech` SHALL serve a public Calcifer Studio page linking to Hibi. `https://hibi.calcifer.tech` SHALL serve a public Hibi page with a product description, a working support contact, and a public Hibi privacy notice linked from Android. The sites SHALL be reachable without login over valid HTTPS, SHALL NOT expose Homepage or internal service links, and SHALL NOT show an unavailable Play Store listing. The public Hibi site SHALL make account deletion discoverable from its navigation and privacy notice and SHALL expose the direct canonical URL `https://hibi.calcifer.tech/delete-account`. Its entry and instructions SHALL load without login; Google verification SHALL be required only to act on an account. The privacy notice SHALL reflect actual identity, shared data, hosting, retention and support practices and SHALL describe which account data is deleted or retained, why, for how long, and how to request help. The site SHALL NOT advertise account deletion or distribution before it is available.

#### Scenario: A visitor opens the websites on or off the Home LAN
- **WHEN** a visitor on the Home LAN or the public Internet requests either site without credentials
- **THEN** the corresponding public page loads over HTTPS without redirecting to the private dashboard or sign-in

#### Scenario: A user opens the Hibi privacy notice
- **WHEN** a user follows the privacy link from Hibi Android or the Hibi site
- **THEN** the same public HTML notice loads without login and provides a real support contact

#### Scenario: A visitor follows the Hibi deletion link
- **WHEN** a visitor opens the public Hibi link from Play Console, site navigation or the privacy notice without an Android installation
- **THEN** the site SHALL show instructions and the start of the Google verification flow without requiring login to read the page
