# OpenSAAB 0.2.30-preview.2 — iOS ARM64 developer preview

OpenSAAB is and always will be free. This is a source/developer preview, not an App Store or TestFlight release. The accompanying unsigned `.app` requires developer signing and is not a normal iPhone installation download. iOS 17 or later and ARM64 are required.

This export retains the exact production sources and original sibling crate layout, without private repository history or research records. See SOURCE_ORIGIN.json for source hashes. No proprietary diagnostic card, firmware, signing credential or provisioning profile is included.

To build: install Xcode and Rust target `aarch64-apple-ios`, then `cd OpenSAAB-iOS/ios` and run `xcodebuild -project OpenSAAB-iOS.xcodeproj -scheme OpenSAAB -sdk iphoneos -configuration Debug -derivedDataPath build/DerivedData CODE_SIGNING_ALLOWED=NO build`. Select your own team/device in Xcode to install a development build. Keep the full version/architecture in the app name and use a new version for changed executable contents.

The native Apple static core and SwiftUI host compile. Shared workflow/UI source adoption does not qualify iPhone hardware. Normal USB/MDI, Bluetooth firmware diagnostics, physical security/donor/programming work and complete Android workflow parity remain unverified or unavailable. Unavailable Full connections remain unavailable. Consent, cancellation, validation and the common no-operator-password policy are retained.

Downloads/testing scope: https://www.opensaab.com/static/t2/download.html
Community: https://discord.gg/FxnFe8vQht
Optional support: https://ko-fi.com/djfremen
