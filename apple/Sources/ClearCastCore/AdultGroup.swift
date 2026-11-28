import Foundation

public enum AdultGroup {
    public static let groupId = "__adult__"
    public static let groupName = "Nutflix"

    private static let adultPattern = #"(?i)(?:^|[\s|:\-\[\(])(?:18\+|21\+|xxx|porn|erotic|nutflix|for\s+adults?|adult\s+time)(?:$|[\s|:\-\]\)])|🔞"#

    private static let adultRegex: NSRegularExpression? = try? NSRegularExpression(pattern: adultPattern, options: [])

    public static func isAdultGroup(_ text: String?) -> Bool {
        guard let raw = text?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return false
        }
        if raw.localizedCaseInsensitiveContains("adult swim") {
            return false
        }
        let range = NSRange(raw.startIndex..<raw.endIndex, in: raw)
        return adultRegex?.firstMatch(in: raw, options: [], range: range) != nil
    }

    public static func isAdultGroupId(_ id: String?) -> Bool {
        guard let raw = id?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return false
        }
        return raw.caseInsensitiveCompare(groupId) == .orderedSame || isAdultGroup(raw)
    }

    /// Double-layer parental override protection matching Android (`AdultGroup.preserveLocalParentalOverrides`)
    /// and Cloud API (`db.js` `cloneDeviceProfile`): pushing or pulling a lineup from an adult-enabled
    /// device can NEVER un-hide adult groups or clear existing PIN locks on this device.
    public static func preserveLocalParentalOverrides(
        local: LineupConfig,
        incoming: LineupConfig
    ) -> LineupConfig {
        let localAdultHidden = (local.hiddenGroups ?? []).filter { isAdultGroupId($0) }
        let localPins = (local.groupPins ?? [:]).filter {
            !$0.key.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            !$0.value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }

        if localAdultHidden.isEmpty && localPins.isEmpty {
            return incoming
        }

        var mergedHidden = incoming.hiddenGroups ?? []
        var seen = Set(mergedHidden)
        for hidden in localAdultHidden where !seen.contains(hidden) {
            mergedHidden.append(hidden)
            seen.insert(hidden)
        }

        var mergedPins = incoming.groupPins ?? [:]
        for (groupKey, pinHash) in localPins {
            mergedPins[groupKey] = pinHash
        }

        var result = incoming
        result.hiddenGroups = mergedHidden
        result.groupPins = mergedPins.isEmpty ? incoming.groupPins : mergedPins
        return result
    }

    /// 32-bit FNV-1a PIN hash matching Android `GroupLock.code(...)` and Web Dashboard.
    public static func pinCodeHash(_ rawPin: String) -> String {
        let clean = rawPin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return "" }
        var hash: UInt32 = 0x811c9dc5
        for byte in clean.utf8 {
            hash ^= UInt32(byte)
            hash = hash &* 0x01000193
        }
        return String(format: "%08x", hash)
    }
}
