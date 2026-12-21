package dev.xperia.aidock.ui

import java.util.Locale

/**
 * UI language. [EN] is the default so the JVM tests (and every phone that is
 * not set to Vietnamese) read exactly as before.
 */
enum class Lang(val key: String) {
    EN("en"),
    VI("vi"),
}

/**
 * The one switch for UI text. Plain Kotlin (no Android resources) so the
 * presentation models stay JVM-testable and the PC-pushed `language` setting
 * wins over the phone's system locale.
 */
object I18n {

    @Volatile
    var lang: Lang = Lang.EN

    /** The text table for the current [lang]. */
    val t: Texts get() = textsFor(lang)

    fun textsFor(lang: Lang): Texts = when (lang) {
        Lang.EN -> EnTexts
        Lang.VI -> ViTexts
    }

    /**
     * The stored `language` setting ("auto" / "en" / "vi") -> [Lang]. "auto"
     * and unknown values follow [systemLanguage] (Vietnamese phones get
     * Vietnamese, everything else English).
     */
    fun resolve(setting: String?, systemLanguage: String = Locale.getDefault().language): Lang =
        when (setting) {
            Lang.EN.key -> Lang.EN
            Lang.VI.key -> Lang.VI
            else -> if (systemLanguage.equals("vi", ignoreCase = true)) Lang.VI else Lang.EN
        }

    /** Apply [setting]; returns true when the language changed. */
    fun apply(setting: String?, systemLanguage: String = Locale.getDefault().language): Boolean {
        val next = resolve(setting, systemLanguage)
        val changed = next != lang
        lang = next
        return changed
    }
}

/**
 * Every user-visible sentence and label. Adding a member here forces both
 * tables to provide it, so a Vietnamese gap is a compile error.
 * Compact units (d/h/m/s), token and money formats stay the same in every
 * language: they must fit the 640x360 tiles.
 */
interface Texts {
    // --- session states
    val needsYou: String
    val working: String
    val background: String
    val done: String
    val idle: String

    // --- connection / empty states
    val offline: String
    fun offlineDetail(hhmm: String): String
    val notConnectedTitle: String
    val notConnectedHint: String
    fun waitingForPcTitle(host: String): String
    val waitingForPcHint: String
    val noSessionsTitle: String
    val noSessionsHint: String
    val linkUsb: String
    val linkWifi: String
    val linkConnecting: String
    val linkReconnecting: String
    fun linkSince(hhmm: String): String

    // --- banner
    fun bannerNeedsYou(project: String): String
    fun bannerFinished(project: String): String
    val bannerNow: String
    val bannerTapHint: String

    // --- relative time
    val justNow: String
    /** Compact "now" (countdowns, sub-second ages). */
    val now: String
    fun ago(label: String): String
    fun inTime(label: String): String

    // --- session activity line
    fun needsApproval(target: String): String
    val finished: String
    fun finishedTurn(turn: String): String
    fun idleSince(hhmm: String): String
    val turnEnded: String
    fun turnEndedAt(hhmm: String): String
    fun running(n: Int): String
    fun scheduled(body: String): String
    val thinking: String
    val session: String
    fun sessionAt(hhmm: String): String

    // --- counts and summaries
    fun sessions(n: Int): String
    fun projects(n: Int): String
    fun sessionsPrefix(n: Int): String
    fun summaryNeedsYou(n: Int): String
    fun summaryWorking(n: Int): String
    fun summaryBackground(n: Int): String
    fun summaryDone(n: Int): String
    fun summaryIdle(n: Int): String

    // --- grid
    val nounSessions: String
    val nounProjects: String
    fun pagerLabel(noun: String, page: Int, pages: Int): String
    fun pagerPrev(noun: String): String
    fun pagerNext(noun: String): String
    val sleeping: String
    val sleepingProjects: String
    fun showSleeping(noun: String, line: String): String
    fun showSession(title: String): String
    fun showInPanel(project: String): String
    fun backTo(project: String): String
    val pin: String
    val unpin: String
    fun showOnPc(project: String): String
    fun endOnPc(project: String): String
    fun showSessionsOf(project: String): String
    val actionShowOnPc: String
    val actionSessions: String
    val projectsTitle: String
    val backToAllProjects: String
    fun onHost(host: String): String
    fun pcs(n: Int): String
    fun pcsOnline(online: Int, total: Int): String

    // --- rail
    val railStatLabels: List<String>
    val projectStatLabels: List<String>
    val tabDetails: String
    val tabAgents: String
    val tabTasks: String
    fun agentsRunning(n: Int): String
    fun tasksRunning(n: Int): String
    fun disabled(label: String): String
    fun stopsIn(remaining: String): String
    fun moreRunning(n: Int): String
    val eyebrowProject: String
    val eyebrowSession: String
    fun actionsFor(title: String): String

    // --- dialogs
    val newDialogTitle: String
    val newDialogConfirm: String
    fun newDialogSub(project: String, host: String): String
    fun endDialogTitle(host: String): String
    val endDialogBody: String
    val endDialogConfirm: String
    val endDialogCancel: String

    // --- toasts
    fun showing(project: String, title: String, host: String): String
    fun ending(project: String, title: String, host: String): String
    fun ended(project: String, title: String, host: String): String
    fun startingNew(project: String, host: String): String
    fun windowNotFound(project: String): String
    val ambiguousWindow: String
    val foregroundDenied: String
    val sessionGone: String
    val pcTimeout: String
    val hostProcess: String
    fun pcError(code: String): String
    val desktopAppSession: String
    fun couldNotEnd(project: String): String
    fun openedIn(window: String): String
    val opened: String
    fun couldNotOpen(project: String): String
    fun startedNew(project: String): String
    val folderGone: String
    val noClaude: String
    val tooSoon: String
    val couldNotStartNew: String
    val couldNotReachPc: String
    val notAuthorized: String
    val badResponse: String

    // --- limits
    val onPace: String
    val burningFast: String
    val plentyLeft: String
    val fullInNow: String
    fun fullIn(time: String): String
    fun runsOutIn(time: String): String
    val runsOut: String
    val resetNote: String
    val week: String
    fun resetAt(hhmm: String, countdown: String): String
    fun resets(hhmm: String, countdown: String): String
    fun spendLine(today: String, sevenDays: String): String
    fun avgPerDay(avg: String): String
    val todayAboveAvg: String
    val todayBelowAvg: String
    fun asOf(hhmm: String): String
    fun evenPace(percent: String): String
    val limitHitBeforeReset: String
    fun atReset(percent: String): String
    fun updated(ago: String): String
    fun avg(amount: String): String
    /** Sunday first. */
    val dayLetters: List<String>
    val todayBar: String
    val today: String
    val last7Days: String
    val details: String
    val backToSessions: String
    fun rateLimitedRetry(time: String): String
    val rateLimited: String
    val networkError: String
    val limitsUnavailable: String
    val plan: String
    val andWord: String
    val barBackToSessions: String
    val barShowDetails: String
    fun planLimits(apps: String, action: String): String

    // --- keep screen on
    val screenAlwaysOn: String
    fun keepScreenOn(mode: String): String

    // --- kiosk PIN
    val pinTitle: String
    val pinMessage: String
    val pinHint: String
    val pinWrong: String
    val ok: String
    val cancel: String

    // --- settings screen
    val settingsTitle: String
    val serverAddress: String
    val port: String
    val token: String
    val sound: String
    val flash: String
    val flashHint: String
    val faceDown: String
    val nightDim: String
    val lightDim: String
    val nightStart: String
    val nightEnd: String
    fun nightLevel(percent: Int): String
    val language: String
    val languageAuto: String
    val save: String
    val saved: String
    val openSystemSettings: String
}

object EnTexts : Texts {
    override val needsYou = "Needs you"
    override val working = "Working"
    override val background = "Background"
    override val done = "Done"
    override val idle = "Idle"

    override val offline = "Offline"
    override fun offlineDetail(hhmm: String) = "data from $hhmm · reconnecting"
    override val notConnectedTitle = "Not connected"
    override val notConnectedHint = "Pairing token missing. Run Install-Dock on the PC."
    override fun waitingForPcTitle(host: String) = "Waiting for $host"
    override val waitingForPcHint = "Start the dock agent on the PC."
    override val noSessionsTitle = "No Claude sessions yet"
    override val noSessionsHint = "Start Claude Code on the PC."
    override val linkUsb = "Connected over USB"
    override val linkWifi = "Connected over Wi-Fi"
    override val linkConnecting = "Connecting"
    override val linkReconnecting = "Reconnecting"
    override fun linkSince(hhmm: String) = ", data from $hhmm"

    override fun bannerNeedsYou(project: String) = "$project needs your approval"
    override fun bannerFinished(project: String) = "$project finished"
    override val bannerNow = "now"
    override val bannerTapHint = "Tap to see it"

    override val justNow = "just now"
    override val now = "now"
    override fun ago(label: String) = "$label ago"
    override fun inTime(label: String) = "in $label"

    override fun needsApproval(target: String) = "Needs approval · $target"
    override val finished = "Finished"
    override fun finishedTurn(turn: String) = "Finished · $turn turn"
    override fun idleSince(hhmm: String) = "Idle since $hhmm"
    override val turnEnded = "Turn ended"
    override fun turnEndedAt(hhmm: String) = "Turn ended $hhmm"
    override fun running(n: Int) = "$n running"
    override fun scheduled(body: String) = "Scheduled · $body"
    override val thinking = "Thinking"
    override val session = "Session"
    override fun sessionAt(hhmm: String) = "Session $hhmm"

    override fun sessions(n: Int) = if (n == 1) "1 session" else "$n sessions"
    override fun projects(n: Int) = if (n == 1) "1 project" else "$n projects"
    override fun sessionsPrefix(n: Int) = "$n sessions · "
    override fun summaryNeedsYou(n: Int) = "$n needs you"
    override fun summaryWorking(n: Int) = "$n working"
    override fun summaryBackground(n: Int) = "$n background"
    override fun summaryDone(n: Int) = "$n done"
    override fun summaryIdle(n: Int) = "$n idle"

    override val nounSessions = "sessions"
    override val nounProjects = "projects"
    override fun pagerLabel(noun: String, page: Int, pages: Int) =
        "$noun page $page of $pages. Tap left for previous, right for next, " +
            "or swipe right for next and left for previous."
    override fun pagerPrev(noun: String) = "Previous page of $noun"
    override fun pagerNext(noun: String) = "Next page of $noun"
    override val sleeping = "Sleeping"
    override val sleepingProjects = "Sleeping projects"
    override fun showSleeping(noun: String, line: String) = "Show sleeping $noun, $line"
    override fun showSession(title: String) = "Show session $title"
    override fun showInPanel(project: String) = "Show $project in the panel"
    override fun backTo(project: String) = "Back to $project"
    override val pin = "Pin"
    override val unpin = "Unpin"
    override fun showOnPc(project: String) = "Show $project on PC"
    override fun endOnPc(project: String) = "End $project on PC"
    override fun showSessionsOf(project: String) = "Show the sessions of $project"
    override val actionShowOnPc = "Show on PC"
    override val actionSessions = "Sessions"
    override val projectsTitle = "Projects"
    override val backToAllProjects = "Back to all projects"
    override fun onHost(host: String) = "on $host"
    override fun pcs(n: Int) = "$n PCs"
    override fun pcsOnline(online: Int, total: Int) = "$online of $total PCs online"

    override val railStatLabels = listOf("Model", "Started", "Turn", "Tokens", "Context", "Cost")
    override val projectStatLabels = listOf("Sessions", "Last active", "Tokens", "Cost", "Model", "Started")
    override val tabDetails = "Details"
    override val tabAgents = "Agents"
    override val tabTasks = "Tasks"
    override fun agentsRunning(n: Int) = "Subagents: $n running"
    override fun tasksRunning(n: Int) = "Background tasks: $n running"
    override fun disabled(label: String) = "$label (disabled)"
    override fun stopsIn(remaining: String) = "stops in $remaining"
    override fun moreRunning(n: Int) = "+$n more running"
    override val eyebrowProject = "PROJECT"
    override val eyebrowSession = "SESSION"
    override fun actionsFor(title: String) = "$title actions"

    override val newDialogTitle = "Start a new session?"
    override val newDialogConfirm = "Start"
    override fun newDialogSub(project: String, host: String) =
        "$project on $host: opens Claude Code there and says hi."
    override fun endDialogTitle(host: String) = "End this session on $host?"
    override val endDialogBody =
        "Claude Code stops for this session and it leaves the list. Unsaved work in the session is lost."
    override val endDialogConfirm = "End session"
    override val endDialogCancel = "Cancel"

    override fun showing(project: String, title: String, host: String) = "Showing $project · $title on $host"
    override fun ending(project: String, title: String, host: String) = "Ending $project · $title on $host"
    override fun ended(project: String, title: String, host: String) = "Ended $project · $title on $host"
    override fun startingNew(project: String, host: String) = "Starting a new session in $project on $host"
    override fun windowNotFound(project: String) = "Couldn't find $project's window on the PC"
    override val ambiguousWindow = "Several windows match - open it on the PC"
    override val foregroundDenied = "Windows blocked bringing the window forward"
    override val sessionGone = "That session has ended"
    override val pcTimeout = "The PC took too long to answer"
    override val hostProcess = "Can't focus this kind of window"
    override fun pcError(code: String) = "PC error ($code)"
    override val desktopAppSession = "Can't end desktop-app sessions from the dock."
    override fun couldNotEnd(project: String) = "Couldn't end $project on the PC"
    override fun openedIn(window: String) = "Opened in $window"
    override val opened = "Opened"
    override fun couldNotOpen(project: String) = "Couldn't open $project on the PC"
    override fun startedNew(project: String) = "Started a new session in $project"
    override val folderGone = "That folder is gone on the PC"
    override val noClaude = "Claude isn't installed on the PC"
    override val tooSoon = "Just started one, wait a moment"
    override val couldNotStartNew = "Couldn't start a new session on the PC"
    override val couldNotReachPc = "Couldn't reach the PC"
    override val notAuthorized = "Not authorized"
    override val badResponse = "Bad response"

    override val onPace = "On pace"
    override val burningFast = "Burning fast"
    override val plentyLeft = "Plenty left"
    override val fullInNow = "Full in now"
    override fun fullIn(time: String) = "Full in ~$time"
    override fun runsOutIn(time: String) = "Runs out in ~$time"
    override val runsOut = "Runs out"
    override val resetNote = "reset"
    override val week = "Week"
    override fun resetAt(hhmm: String, countdown: String) = "$hhmm · in $countdown"
    override fun resets(hhmm: String, countdown: String) = "resets $hhmm · $countdown"
    override fun spendLine(today: String, sevenDays: String) = "$today today · $sevenDays last 7 days"
    override fun avgPerDay(avg: String) = "avg $avg/day"
    override val todayAboveAvg = "today above avg"
    override val todayBelowAvg = "today below avg"
    override fun asOf(hhmm: String) = "as of $hhmm"
    override fun evenPace(percent: String) = "even pace $percent"
    override val limitHitBeforeReset = "limit hit before reset"
    override fun atReset(percent: String) = "~$percent at reset"
    override fun updated(ago: String) = "updated $ago"
    override fun avg(amount: String) = "avg $amount"
    override val dayLetters = listOf("S", "M", "T", "W", "T", "F", "S")
    override val todayBar = "Today"
    override val today = "Today"
    override val last7Days = "Last 7 days"
    override val details = "Details ›"
    override val backToSessions = "‹ Sessions"
    override fun rateLimitedRetry(time: String) = "rate limited, retry $time"
    override val rateLimited = "rate limited"
    override val networkError = "network error"
    override val limitsUnavailable = "limits unavailable"
    override val plan = "Plan"
    override val andWord = "and"
    override val barBackToSessions = "back to sessions"
    override val barShowDetails = "show limit details"
    override fun planLimits(apps: String, action: String) = "$apps plan limits, $action"

    override val screenAlwaysOn = "Screen always on"
    override fun keepScreenOn(mode: String) = "Keep screen on: $mode"

    override val pinTitle = "Enter PIN"
    override val pinMessage = "Enter the dock PIN to open settings."
    override val pinHint = "PIN"
    override val pinWrong = "Incorrect PIN"
    override val ok = "OK"
    override val cancel = "Cancel"

    override val settingsTitle = "‹ Settings"
    override val serverAddress = "Server address (LAN host, empty = USB only)"
    override val port = "Port"
    override val token = "Bearer token"
    override val sound = "Notification sound"
    override val flash = "Blink camera flash when an agent needs you"
    override val flashHint = "Not during the night dim window. Any touch stops it."
    override val faceDown = "Face down = quiet (no sound, flash or wake)"
    override val nightDim = "Night dim window"
    override val lightDim = "Also dim when the room is dark (light sensor)"
    override val nightStart = "Night dim start (HH:mm)"
    override val nightEnd = "Night dim end (HH:mm)"
    override fun nightLevel(percent: Int) = "Night dim level ($percent%)"
    override val language = "Language"
    override val languageAuto = "Same as the phone"
    override val save = "SAVE"
    override val saved = "Saved"
    override val openSystemSettings = "Open system settings"
}

object ViTexts : Texts {
    override val needsYou = "Cần bạn"
    override val working = "Đang làm"
    override val background = "Chạy nền"
    override val done = "Xong"
    override val idle = "Nghỉ"

    override val offline = "Mất kết nối"
    override fun offlineDetail(hhmm: String) = "dữ liệu lúc $hhmm · đang kết nối lại"
    override val notConnectedTitle = "Chưa kết nối"
    override val notConnectedHint = "Thiếu mã ghép nối. Hãy chạy Install-Dock trên PC."
    override fun waitingForPcTitle(host: String) = "Đang chờ $host"
    override val waitingForPcHint = "Hãy bật dock agent trên PC."
    override val noSessionsTitle = "Chưa có phiên Claude nào"
    override val noSessionsHint = "Hãy mở Claude Code trên PC."
    override val linkUsb = "Đã kết nối qua USB"
    override val linkWifi = "Đã kết nối qua Wi-Fi"
    override val linkConnecting = "Đang kết nối"
    override val linkReconnecting = "Đang kết nối lại"
    override fun linkSince(hhmm: String) = ", dữ liệu lúc $hhmm"

    override fun bannerNeedsYou(project: String) = "$project cần bạn duyệt"
    override fun bannerFinished(project: String) = "$project đã xong"
    override val bannerNow = "vừa xong"
    override val bannerTapHint = "Chạm để xem"

    override val justNow = "vừa xong"
    override val now = "ngay"
    override fun ago(label: String) = "$label trước"
    override fun inTime(label: String) = "còn $label"

    override fun needsApproval(target: String) = "Cần duyệt · $target"
    override val finished = "Đã xong"
    override fun finishedTurn(turn: String) = "Đã xong · lượt $turn"
    override fun idleSince(hhmm: String) = "Nghỉ từ $hhmm"
    override val turnEnded = "Hết lượt"
    override fun turnEndedAt(hhmm: String) = "Hết lượt $hhmm"
    override fun running(n: Int) = "$n đang chạy"
    override fun scheduled(body: String) = "Đã hẹn giờ · $body"
    override val thinking = "Đang nghĩ"
    override val session = "Phiên"
    override fun sessionAt(hhmm: String) = "Phiên $hhmm"

    override fun sessions(n: Int) = "$n phiên"
    override fun projects(n: Int) = "$n dự án"
    override fun sessionsPrefix(n: Int) = "$n phiên · "
    override fun summaryNeedsYou(n: Int) = "$n cần bạn"
    override fun summaryWorking(n: Int) = "$n đang làm"
    override fun summaryBackground(n: Int) = "$n chạy nền"
    override fun summaryDone(n: Int) = "$n xong"
    override fun summaryIdle(n: Int) = "$n nghỉ"

    override val nounSessions = "phiên"
    override val nounProjects = "dự án"
    override fun pagerLabel(noun: String, page: Int, pages: Int) =
        "Trang $page trên $pages của $noun. Chạm bên trái để lùi, bên phải để tới, " +
            "hoặc vuốt phải để tới và vuốt trái để lùi."
    override fun pagerPrev(noun: String) = "Trang $noun trước"
    override fun pagerNext(noun: String) = "Trang $noun sau"
    override val sleeping = "Đang ngủ"
    override val sleepingProjects = "Dự án đang ngủ"
    override fun showSleeping(noun: String, line: String) = "Xem $noun đang ngủ, $line"
    override fun showSession(title: String) = "Xem phiên $title"
    override fun showInPanel(project: String) = "Xem $project trong bảng bên"
    override fun backTo(project: String) = "Quay lại $project"
    override val pin = "Ghim"
    override val unpin = "Bỏ ghim"
    override fun showOnPc(project: String) = "Mở $project trên PC"
    override fun endOnPc(project: String) = "Kết thúc $project trên PC"
    override fun showSessionsOf(project: String) = "Xem các phiên của $project"
    override val actionShowOnPc = "Mở trên PC"
    override val actionSessions = "Phiên"
    override val projectsTitle = "Dự án"
    override val backToAllProjects = "Quay lại tất cả dự án"
    override fun onHost(host: String) = "trên $host"
    override fun pcs(n: Int) = "$n PC"
    override fun pcsOnline(online: Int, total: Int) = "$online/$total PC đang bật"

    override val railStatLabels = listOf("Mô hình", "Bắt đầu", "Lượt", "Token", "Ngữ cảnh", "Chi phí")
    override val projectStatLabels = listOf("Phiên", "Lần cuối", "Token", "Chi phí", "Mô hình", "Bắt đầu")
    override val tabDetails = "Chi tiết"
    override val tabAgents = "Agent"
    override val tabTasks = "Tác vụ"
    override fun agentsRunning(n: Int) = "Subagent: $n đang chạy"
    override fun tasksRunning(n: Int) = "Tác vụ nền: $n đang chạy"
    override fun disabled(label: String) = "$label (đang tắt)"
    override fun stopsIn(remaining: String) = "dừng sau $remaining"
    override fun moreRunning(n: Int) = "+$n việc khác đang chạy"
    override val eyebrowProject = "DỰ ÁN"
    override val eyebrowSession = "PHIÊN"
    override fun actionsFor(title: String) = "Thao tác cho $title"

    override val newDialogTitle = "Mở phiên mới?"
    override val newDialogConfirm = "Mở"
    override fun newDialogSub(project: String, host: String) =
        "$project trên $host: mở Claude Code ở đó và gửi một lời chào."
    override fun endDialogTitle(host: String) = "Kết thúc phiên này trên $host?"
    override val endDialogBody =
        "Claude Code sẽ dừng phiên này và phiên rời khỏi danh sách. Việc chưa lưu trong phiên sẽ mất."
    override val endDialogConfirm = "Kết thúc"
    override val endDialogCancel = "Hủy"

    override fun showing(project: String, title: String, host: String) = "Đang mở $project · $title trên $host"
    override fun ending(project: String, title: String, host: String) = "Đang kết thúc $project · $title trên $host"
    override fun ended(project: String, title: String, host: String) = "Đã kết thúc $project · $title trên $host"
    override fun startingNew(project: String, host: String) = "Đang mở phiên mới trong $project trên $host"
    override fun windowNotFound(project: String) = "Không tìm thấy cửa sổ của $project trên PC"
    override val ambiguousWindow = "Có nhiều cửa sổ khớp, hãy mở trên PC"
    override val foregroundDenied = "Windows không cho đưa cửa sổ lên trước"
    override val sessionGone = "Phiên đó đã kết thúc"
    override val pcTimeout = "PC trả lời quá lâu"
    override val hostProcess = "Không thể đưa loại cửa sổ này lên trước"
    override fun pcError(code: String) = "Lỗi PC ($code)"
    override val desktopAppSession = "Không thể kết thúc phiên của ứng dụng desktop từ dock."
    override fun couldNotEnd(project: String) = "Không kết thúc được $project trên PC"
    override fun openedIn(window: String) = "Đã mở trong $window"
    override val opened = "Đã mở"
    override fun couldNotOpen(project: String) = "Không mở được $project trên PC"
    override fun startedNew(project: String) = "Đã mở phiên mới trong $project"
    override val folderGone = "Thư mục đó không còn trên PC"
    override val noClaude = "PC chưa cài Claude"
    override val tooSoon = "Vừa mở một phiên, chờ chút nhé"
    override val couldNotStartNew = "Không mở được phiên mới trên PC"
    override val couldNotReachPc = "Không kết nối được tới PC"
    override val notAuthorized = "Không có quyền"
    override val badResponse = "PC trả về dữ liệu lỗi"

    override val onPace = "Đúng nhịp"
    override val burningFast = "Dùng nhanh"
    override val plentyLeft = "Còn nhiều"
    override val fullInNow = "Đầy ngay"
    override fun fullIn(time: String) = "Đầy sau ~$time"
    override fun runsOutIn(time: String) = "Hết sau ~$time"
    override val runsOut = "Sẽ hết"
    override val resetNote = "đã làm mới"
    override val week = "Tuần"
    override fun resetAt(hhmm: String, countdown: String) = "$hhmm · còn $countdown"
    override fun resets(hhmm: String, countdown: String) = "làm mới $hhmm · $countdown"
    override fun spendLine(today: String, sevenDays: String) = "$today hôm nay · $sevenDays 7 ngày qua"
    override fun avgPerDay(avg: String) = "TB $avg/ngày"
    override val todayAboveAvg = "hôm nay cao hơn TB"
    override val todayBelowAvg = "hôm nay thấp hơn TB"
    override fun asOf(hhmm: String) = "lúc $hhmm"
    override fun evenPace(percent: String) = "nhịp đều $percent"
    override val limitHitBeforeReset = "chạm giới hạn trước khi làm mới"
    override fun atReset(percent: String) = "~$percent lúc làm mới"
    override fun updated(ago: String) = "cập nhật $ago"
    override fun avg(amount: String) = "TB $amount"
    override val dayLetters = listOf("CN", "T2", "T3", "T4", "T5", "T6", "T7")
    override val todayBar = "Nay"
    override val today = "Hôm nay"
    override val last7Days = "7 ngày qua"
    override val details = "Chi tiết ›"
    override val backToSessions = "‹ Phiên"
    override fun rateLimitedRetry(time: String) = "bị giới hạn, thử lại sau $time"
    override val rateLimited = "bị giới hạn tần suất"
    override val networkError = "lỗi mạng"
    override val limitsUnavailable = "chưa có số liệu giới hạn"
    override val plan = "Gói"
    override val andWord = "và"
    override val barBackToSessions = "quay lại danh sách phiên"
    override val barShowDetails = "xem chi tiết giới hạn"
    override fun planLimits(apps: String, action: String) = "Giới hạn gói $apps, $action"

    override val screenAlwaysOn = "Luôn sáng màn hình"
    override fun keepScreenOn(mode: String) = "Giữ màn hình sáng: $mode"

    override val pinTitle = "Nhập mã PIN"
    override val pinMessage = "Nhập mã PIN của dock để mở cài đặt."
    override val pinHint = "PIN"
    override val pinWrong = "Sai mã PIN"
    override val ok = "OK"
    override val cancel = "Hủy"

    override val settingsTitle = "‹ Cài đặt"
    override val serverAddress = "Địa chỉ máy chủ (máy trong LAN, để trống = chỉ USB)"
    override val port = "Cổng"
    override val token = "Mã bearer token"
    override val sound = "Âm báo"
    override val flash = "Nháy đèn flash khi agent cần bạn"
    override val flashHint = "Không nháy trong giờ giảm sáng ban đêm. Chạm vào màn hình để tắt."
    override val faceDown = "Úp máy = yên lặng (không âm, không flash, không bật màn hình)"
    override val nightDim = "Giảm sáng ban đêm"
    override val lightDim = "Cũng giảm sáng khi phòng tối (cảm biến ánh sáng)"
    override val nightStart = "Bắt đầu giảm sáng (HH:mm)"
    override val nightEnd = "Kết thúc giảm sáng (HH:mm)"
    override fun nightLevel(percent: Int) = "Mức giảm sáng ($percent%)"
    override val language = "Ngôn ngữ"
    override val languageAuto = "Theo điện thoại"
    override val save = "LƯU"
    override val saved = "Đã lưu"
    override val openSystemSettings = "Mở cài đặt hệ thống"
}
