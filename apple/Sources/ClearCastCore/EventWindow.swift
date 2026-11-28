import Foundation

public enum EventWindow {
    public static let preEventWindowMs: Int64 = 90 * 60 * 1000
    public static let postEventGraceMs: Int64 = 30 * 60 * 1000

    private static let notLivePattern = #"(?i)\b(?:no\s+event|no\s+live\s+event|no\s+game|no\s+match|no\s+broadcast(?:ing)?|off[\s\-]?air|not\s+live|coming\s+soon|stay\s+tuned|sendepause|signing\s+off|offline|placeholder)\b"#
    private static let notLiveRegex: NSRegularExpression? = try? NSRegularExpression(pattern: notLivePattern, options: [])

    public static func isNotLivePlaceholder(_ title: String) -> Bool {
        let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        let range = NSRange(trimmed.startIndex..<trimmed.endIndex, in: trimmed)
        return notLiveRegex?.firstMatch(in: trimmed, options: [], range: range) != nil
    }

    public static func isChannelVisible(_ channel: CloudChannel, at nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Bool {
        if isNotLivePlaceholder(channel.name) {
            return false
        }
        guard channel.isEventSlot == true else {
            return true
        }
        guard let start = channel.eventStartMs, let end = channel.eventEndMs else {
            return true
        }
        if start < 0 {
            return true
        }
        return nowMs >= (start - preEventWindowMs) && nowMs < (end + postEventGraceMs)
    }

    public static func isTwentyFourSeven(_ channel: CloudChannel) -> Bool {
        let group = channel.groupTitle ?? ""
        return group.contains("24/7") || channel.name.contains("24/7")
    }
}
