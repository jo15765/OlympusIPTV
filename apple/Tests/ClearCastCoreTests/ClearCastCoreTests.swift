import XCTest
@testable import ClearCastCore

final class ClearCastCoreTests: XCTestCase {
    func testPinHashMatchesAndroidAndWebDashboard() {
        XCTAssertEqual(AdultGroup.pinCodeHash("1234"), "fdc422fd")
    }

    func testAdultGroupDetectionExcludesAdultSwim() {
        XCTAssertTrue(AdultGroup.isAdultGroup("USA | 18+ VIP"))
        XCTAssertTrue(AdultGroup.isAdultGroup("XXX Movies"))
        XCTAssertTrue(AdultGroup.isAdultGroup("Nutflix"))
        XCTAssertTrue(AdultGroup.isAdultGroupId(AdultGroup.groupId))
        XCTAssertFalse(AdultGroup.isAdultGroup("Adult Swim 24/7"))
        XCTAssertFalse(AdultGroup.isAdultGroup("Sports HD"))
    }

    func testPushedConfigNeverUnhidesLocalAdultGroupOrClearsPins() {
        let localRestricted = LineupConfig(
            hiddenGroups: [AdultGroup.groupId, "XXX 18+ VIP", "Kids"],
            groupPins: [AdultGroup.groupId: AdultGroup.pinCodeHash("4321")]
        )
        let incomingAdultEnabled = LineupConfig(
            groupOrder: ["Sports", "News"],
            hiddenGroups: ["News"],
            groupPins: [:]
        )

        let merged = AdultGroup.preserveLocalParentalOverrides(
            local: localRestricted,
            incoming: incomingAdultEnabled
        )

        XCTAssertTrue(merged.hiddenGroups?.contains(AdultGroup.groupId) == true)
        XCTAssertTrue(merged.hiddenGroups?.contains("XXX 18+ VIP") == true)
        XCTAssertTrue(merged.hiddenGroups?.contains("News") == true)
        XCTAssertFalse(merged.hiddenGroups?.contains("Kids") == true)
        XCTAssertEqual(merged.groupPins?[AdultGroup.groupId], AdultGroup.pinCodeHash("4321"))
        XCTAssertEqual(merged.groupOrder, ["Sports", "News"])
    }

    func testEventWindow90MinPreAnd30MinPostHardCutoff() {
        let startMs: Int64 = 1_800_000_000_000
        let endMs: Int64 = startMs + 2 * 60 * 60 * 1000
        let game = CloudChannel(
            id: "espn-16",
            name: "ESPN+ 16: Akron vs. West Virginia",
            streamUrl: "https://example.com/live/16.m3u8",
            isEventSlot: true,
            eventStartMs: startMs,
            eventEndMs: endMs
        )

        XCTAssertFalse(EventWindow.isChannelVisible(game, at: startMs - 91 * 60 * 1000))
        XCTAssertTrue(EventWindow.isChannelVisible(game, at: startMs - 75 * 60 * 1000))
        XCTAssertTrue(EventWindow.isChannelVisible(game, at: endMs + 29 * 60 * 1000))
        XCTAssertFalse(EventWindow.isChannelVisible(game, at: endMs + 30 * 60 * 1000))

        let placeholder = CloudChannel(
            id: "espn-12",
            name: "ESPN+ 12: NO EVENT",
            streamUrl: "https://example.com/live/12.m3u8"
        )
        XCTAssertFalse(EventWindow.isChannelVisible(placeholder, at: startMs))
    }

    func testCatalogSyncJsonRoundTrip() throws {
        let json = """
        {
          "categories": [{"id": "cat1", "name": "USA Sports", "kind": "live"}],
          "channels": [{
            "id": "ch1",
            "name": "ESPN HD",
            "streamUrl": "https://example.com/live/1.m3u8",
            "logoUrl": "https://example.com/logo.png",
            "groupTitle": "USA Sports",
            "categoryId": "cat1",
            "kind": "live",
            "isEventSlot": false,
            "tvArchive": true,
            "tvArchiveDuration": 3
          }],
          "stamp": 1732800000000
        }
        """.data(using: .utf8)!

        let decoded = try JSONDecoder().decode(CatalogSyncResponse.self, from: json)
        XCTAssertEqual(decoded.categories.count, 1)
        XCTAssertEqual(decoded.channels.first?.name, "ESPN HD")
        XCTAssertEqual(decoded.channels.first?.tvArchive, true)
    }

    func testLiveCatalogIndexPinsNutflixLastAndHonorsGroupOrderAndAdultHide() {
        let cats = [
            CloudCategory(id: "news", name: "News", kind: "live"),
            CloudCategory(id: "sports", name: "Sports", kind: "live"),
            CloudCategory(id: "xxx", name: "18+ VIP", kind: "live")
        ]
        let channels = [
            CloudChannel(id: "c1", name: "CNN", streamUrl: "https://example.com/1.m3u8", groupTitle: "News", categoryId: "news", kind: "live"),
            CloudChannel(id: "c2", name: "ESPN", streamUrl: "https://example.com/2.m3u8", groupTitle: "Sports", categoryId: "sports", kind: "live"),
            CloudChannel(id: "c3", name: "24/7 Seinfeld", streamUrl: "https://example.com/3.m3u8", groupTitle: "24/7 Comedy", categoryId: "news", kind: "live"),
            CloudChannel(id: "c4", name: "Adult Channel", streamUrl: "https://example.com/4.m3u8", groupTitle: "18+ VIP", categoryId: "xxx", kind: "live")
        ]

        let openLineup = LineupConfig(groupOrder: ["sports", "news"], hiddenGroups: [])
        let openIndex = LiveCatalogIndex.build(categories: cats, channels: channels, lineup: openLineup, favoriteIds: ["c2"])
        XCTAssertEqual(openIndex.groups.map(\.id), ["__favorites__", "__247__", "sports", "news", AdultGroup.groupId])
        XCTAssertEqual(openIndex.channelsByGroupId[AdultGroup.groupId]?.count, 1)

        let restrictedLineup = LineupConfig(groupOrder: ["sports", "news"], hiddenGroups: [AdultGroup.groupId])
        let restrictedIndex = LiveCatalogIndex.build(categories: cats, channels: channels, lineup: restrictedLineup, favoriteIds: ["c2"])
        XCTAssertFalse(restrictedIndex.groups.contains { $0.id == AdultGroup.groupId })
        XCTAssertNil(restrictedIndex.channelsByGroupId[AdultGroup.groupId])
    }
}
