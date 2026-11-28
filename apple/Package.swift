// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "ClearCastCore",
    platforms: [
        .iOS(.v16),
        .tvOS(.v16),
        .macOS(.v13)
    ],
    products: [
        .library(
            name: "ClearCastCore",
            targets: ["ClearCastCore"]
        )
    ],
    targets: [
        .target(
            name: "ClearCastCore",
            path: "Sources/ClearCastCore"
        ),
        .testTarget(
            name: "ClearCastCoreTests",
            dependencies: ["ClearCastCore"],
            path: "Tests/ClearCastCoreTests"
        )
    ]
)
