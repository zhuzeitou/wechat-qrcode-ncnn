// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "ZZTQRCode",
    platforms: [.iOS(.v13)],
    products: [.library(name: "ZZTQRCode", targets: ["ZZTQRCode"])],
    targets: [
        .binaryTarget(name: "zzt_qrcode", path: "Frameworks/zzt_qrcode.xcframework"),
        .target(name: "ZZTQRCode", dependencies: ["zzt_qrcode"]),
        .testTarget(name: "ZZTQRCodeTests", dependencies: ["ZZTQRCode"])
    ]
)
