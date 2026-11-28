import Foundation

public struct LiveCatalogIndex: Sendable {
    public let groups: [CloudCategory]
    public let channelsByGroupId: [String: [CloudChannel]]

    public init(groups: [CloudCategory] = [], channelsByGroupId: [String: [CloudChannel]] = [:]) {
        self.groups = groups
        self.channelsByGroupId = channelsByGroupId
    }

    public static func build(
        categories: [CloudCategory],
        channels: [CloudChannel],
        lineup: LineupConfig,
        favoriteIds: Set<String>
    ) -> LiveCatalogIndex {
        let hiddenGroups = Set(lineup.hiddenGroups ?? [])
        let hiddenChannels = Set(lineup.hiddenChannels ?? [])
        let adultHidden = hiddenGroups.contains { AdultGroup.isAdultGroupId($0) }
        let groupRenames = lineup.groupNames ?? [:]
        let channelRenames = lineup.channelNames ?? [:]
        let channelOrders = lineup.channelOrder ?? [:]

        var buckets: [String: [CloudChannel]] = [:]
        var favoritesBucket: [CloudChannel] = []
        var twentyFourSevenBucket: [CloudChannel] = []
        var adultBucket: [CloudChannel] = []

        favoritesBucket.reserveCapacity(favoriteIds.count)

        for raw in channels {
            if hiddenChannels.contains(raw.id) { continue }
            let channel: CloudChannel
            if let renamed = channelRenames[raw.id], !renamed.isEmpty, renamed != raw.name {
                channel = CloudChannel(
                    id: raw.id,
                    name: renamed,
                    streamUrl: raw.streamUrl,
                    logoUrl: raw.logoUrl,
                    groupTitle: raw.groupTitle,
                    categoryId: raw.categoryId,
                    kind: raw.kind,
                    seriesId: raw.seriesId,
                    season: raw.season,
                    isEventSlot: raw.isEventSlot,
                    eventStartMs: raw.eventStartMs,
                    eventEndMs: raw.eventEndMs,
                    tvArchive: raw.tvArchive,
                    tvArchiveDuration: raw.tvArchiveDuration
                )
            } else {
                channel = raw
            }

            let isAdult = AdultGroup.isAdultGroup(channel.groupTitle) || AdultGroup.isAdultGroupId(channel.categoryId)
            if isAdult {
                if !adultHidden {
                    adultBucket.append(channel)
                }
                continue
            }

            if favoriteIds.contains(channel.id) {
                favoritesBucket.append(channel)
            }
            if EventWindow.isTwentyFourSeven(channel) {
                twentyFourSevenBucket.append(channel)
            }
            if let catId = channel.categoryId, !catId.isEmpty {
                buckets[catId, default: []].append(channel)
            }
        }

        if !favoritesBucket.isEmpty {
            buckets["__favorites__"] = favoritesBucket
        }
        if !twentyFourSevenBucket.isEmpty {
            buckets["__247__"] = twentyFourSevenBucket
        }
        if !adultBucket.isEmpty && !adultHidden {
            buckets[AdultGroup.groupId] = adultBucket
        }

        for (groupId, orderIds) in channelOrders where !orderIds.isEmpty {
            guard let list = buckets[groupId], list.count > 1 else { continue }
            var rank: [String: Int] = [:]
            rank.reserveCapacity(orderIds.count)
            for (idx, id) in orderIds.enumerated() {
                rank[id] = idx
            }
            buckets[groupId] = list.sorted { a, b in
                let ra = rank[a.id] ?? Int.max
                let rb = rank[b.id] ?? Int.max
                return ra != rb ? ra < rb : a.name.localizedCaseInsensitiveCompare(b.name) == .orderedAscending
            }
        }

        var orderedGroups: [CloudCategory] = []
        if !favoritesBucket.isEmpty {
            orderedGroups.append(CloudCategory(id: "__favorites__", name: "Favorites", kind: "live"))
        }
        if !twentyFourSevenBucket.isEmpty {
            orderedGroups.append(CloudCategory(id: "__247__", name: "24/7 Channels", kind: "live"))
        }

        var regularGroups: [CloudCategory] = []
        var seen = Set<String>()
        for cat in categories {
            if AdultGroup.isAdultGroup(cat.name) || AdultGroup.isAdultGroupId(cat.id) { continue }
            if hiddenGroups.contains(cat.id) || hiddenGroups.contains(cat.name) { continue }
            if seen.insert(cat.id).inserted {
                let displayName = groupRenames[cat.id] ?? cat.name
                regularGroups.append(CloudCategory(id: cat.id, name: displayName, kind: "live"))
            }
        }

        if let groupOrder = lineup.groupOrder, !groupOrder.isEmpty {
            var orderRank: [String: Int] = [:]
            orderRank.reserveCapacity(groupOrder.count)
            for (idx, key) in groupOrder.enumerated() {
                orderRank[key] = idx
            }
            regularGroups.sort { a, b in
                let ra = orderRank[a.id] ?? orderRank[a.name] ?? Int.max
                let rb = orderRank[b.id] ?? orderRank[b.name] ?? Int.max
                return ra < rb
            }
        }

        orderedGroups.append(contentsOf: regularGroups)

        if !adultBucket.isEmpty && !adultHidden {
            orderedGroups.append(CloudCategory(id: AdultGroup.groupId, name: AdultGroup.groupName, kind: "live"))
        }

        return LiveCatalogIndex(groups: orderedGroups, channelsByGroupId: buckets)
    }
}
