package clubapp.server

import clubapp.database.CampusDatabase
import clubapp.domain.codec.CalendarIcsCodec
import clubapp.domain.codec.QrCodeSvg
import clubapp.domain.codec.SafeCsvCodec
import clubapp.domain.model.*
import clubapp.domain.policy.ActivityLifecycle
import clubapp.domain.policy.EligibilityEvaluator
import clubapp.domain.policy.ScheduleConflictDetector
import clubapp.domain.service.ActivityService
import clubapp.domain.service.localize
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.sync.withLock

private val loginRoles = setOf("student", "teacher", "officer", "admin")

// Clean Pebble View-Models (zero template reflection ambiguity)
data class ActivityCardVm(
    val id: String,
    val shortCode: String,
    val title: String,
    val clubName: String,
    val clubAvatar: ClubAvatarVm,
    val location: String,
    val prevLocation: String?,
    val zoneId: String,
    val coverPath: String,
    val startHhMm: String,
    val endHhMm: String,
    val monthShort: String,
    val dayNum: String,
    val dateLabel: String,
    val weekdayLabel: String,
    val deadlineFormatted: String,
    val draftStart: String,
    val draftEnd: String,
    val draftDeadline: String,
    val capacity: Int,
    val confirmedCount: Int,
    val spotsLeft: Int,
    val waitlistedCount: Int,
    val derivedStatus: String,
    val storedState: String,
    val myStatus: String,      // "", "REGISTERED", "WAITLISTED"
    val cancelRegistrationId: String?,
    val myRefCode: String,
    val myWaitlistPos: Int,
    val hasConflict: Boolean,
    val conflictTitle: String,
    val eligible: Boolean,
    val ineligReason: String,
    val intro: String,
    val reqText: String,
    val returnReason: String?,
    val vibe: VibeTheme
)

data class DateGroupVm(
    val dateLabel: String,
    val weekdayLabel: String,
    val items: List<ActivityCardVm>
)

data class ClubAvatarVm(
    val code: String,
    val colorHex: String,
    val icon: String,
    val emblemPath: String?
)

data class ClubVm(
    val id: String,
    val code: String,
    val avatar: ClubAvatarVm,
    val name: String,
    val categoryName: String,
    val rankTag: String,
    val rankStyle: String,
    val advisorUnit: String,
    val desc: String,
    val membersCount: Int,
    val recruiting: Boolean,
    val recruitNote: String
)

data class NewsVm(
    val id: String,
    val clubName: String,
    val dateShort: String,
    val title: String,
    val body: String,
    val isRecruitment: Boolean,
    val linkedActivityId: String?,
    val linkedActivityTitle: String?
)

data class PassVm(
    val regId: String,
    val refCode: String,
    val status: String,
    val statusLabel: String,
    val studentId: String,
    val activityId: String,
    val shortCode: String,
    val title: String,
    val clubName: String,
    val clubAvatar: ClubAvatarVm,
    val dateLabel: String,
    val startHhMm: String,
    val endHhMm: String,
    val location: String,
    val prevLocation: String?
)

data class NotificationVm(
    val id: String,
    val title: String,
    val body: String,
    val timeShort: String,
    val unread: Boolean,
    val targetUrl: String?
)

fun Application.configureRoutes(ctx: AppContext) {
    routing {
        staticResources("/assets", "static/assets")
        staticResources("/css", "static/css")
        staticResources("/js", "static/js")

        get("/manifest.webmanifest") {
            val stream = javaClass.classLoader.getResourceAsStream("static/manifest.webmanifest")
            if (stream == null) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respondBytes(stream.readBytes(), ContentType("application", "manifest+json"))
            }
        }

        get("/sw.js") {
            val stream = javaClass.classLoader.getResourceAsStream("static/sw.js")
            if (stream == null) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respondBytes(stream.readBytes(), ContentType.Application.JavaScript)
            }
        }

        // ------------------------------------------------------------------
        // LOCALE & DEV PERSONA SWITCHER
        // ------------------------------------------------------------------
        post("/locale") {
            val params = call.receiveParameters()
            val sess = call.currentSession()
            val nextLang = if (sess.lang == "zh") "en" else "zh"
            call.sessions.set(sess.copy(lang = nextLang))
            call.respondRedirect(sanitizeReturnPath(params["returnTo"]), permanent = false)
        }

        post("/dev/switch") {
            if (!ctx.devMode) {
                call.respond(HttpStatusCode.NotFound)
                return@post
            }
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val targetUser = params["userId"]?.trim().orEmpty()
            val exists = ctx.txRunner.inTransaction { ctx.userRepo.findById(targetUser) != null }
            if (!exists) {
                call.respond(HttpStatusCode.BadRequest)
                return@post
            }
            val sess = call.currentSession()
            call.sessions.set(sess.copy(userId = targetUser, csrfToken = AppSession.newCsrfToken()))
            val dest = when (targetUser) {
                "T-00891" -> "/review"
                "2023110418" -> "/manage"
                else -> "/"
            }
            call.respondRedirect(dest, permanent = false)
        }

        post("/dev/reset") {
            if (!ctx.devMode) {
                call.respond(HttpStatusCode.NotFound)
                return@post
            }
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            CampusDatabase.resetSeedData(ctx.db, ctx.snapshotDir)
            CampusDatabase.ensureDemoAdministrator(ctx.db)
            val sess = call.currentSession()
            call.sessions.set(sess.copy(flash = if (sess.lang == "zh") "演示数据已重置" else "Demo dataset reset"))
            call.respondRedirect("/", permanent = false)
        }

        // ------------------------------------------------------------------
        // SIMULATED SWJTU UNIFIED IDENTITY SSO (AUTH-01, AUTH-02)
        // ------------------------------------------------------------------
        get("/login") {
            val returnTo = sanitizeReturnPath(call.request.queryParameters["returnTo"])
            val role = call.request.queryParameters["role"]?.takeIf { it in loginRoles } ?: "student"
            val err = call.request.queryParameters["error"] == "1"
            call.respondPage(
                ctx,
                "login.peb",
                "",
                mapOf("returnTo" to returnTo, "loginError" to err, "loginRole" to role)
            )
        }

        post("/login") {
            val params = call.receiveParameters()
            val userId = params["userId"]?.trim().orEmpty()
            val password = params["password"].orEmpty()
            val returnTo = sanitizeReturnPath(params["returnTo"])

            val requestedRole = params["role"]
            val account = ctx.txRunner.inTransaction {
                if (!ctx.devMode && userId == CampusDatabase.DEMO_ADMIN_ID) return@inTransaction null
                val roles = ctx.userRepo.resolveRoleContext(userId) ?: return@inTransaction null
                val matches = when (requestedRole) {
                    null -> userId != CampusDatabase.DEMO_ADMIN_ID
                    "student" -> roles.user.yearOfStudy > 0
                    "teacher" -> roles.isTeacher
                    "officer" -> roles.isOfficer
                    "admin" -> roles.isAdmin
                    else -> false
                }
                if (matches) ctx.identityProvider.authenticate(userId, password) else null
            }
            if (account == null) {
                val enc = returnTo.encodeURLParameter()
                val selectedRole = requestedRole?.takeIf { it in loginRoles } ?: "student"
                call.respondRedirect("/login?error=1&returnTo=$enc&role=$selectedRole", permanent = false)
                return@post
            }
            val old = call.currentSession()
            // Renew CSRF token upon authentication (OWASP Session Fixation guard NF-03)
            call.sessions.set(
                AppSession(
                    userId = account.userId,
                    lang = old.lang,
                    csrfToken = AppSession.newCsrfToken()
                )
            )
            val landing = if (returnTo == "/") {
                when (requestedRole) {
                    "teacher" -> "/review"
                    "officer" -> "/manage"
                    "admin" -> "/admin"
                    else -> "/"
                }
            } else returnTo
            call.respondRedirect(landing, permanent = false)
        }

        post("/logout") {
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val lang = call.currentSession().lang
            call.sessions.clear<AppSession>()
            call.sessions.set(AppSession(lang = lang))
            call.respondRedirect("/login", permanent = false)
        }

        // ------------------------------------------------------------------
        // QR VECTOR ENDPOINT (Publicly scannable SVG)
        // ------------------------------------------------------------------
        get("/qr/{shortCode}.svg") {
            val code = call.parameters["shortCode"]?.trim()?.uppercase().orEmpty()
            val published = ctx.txRunner.inTransaction {
                ctx.activityRepo.findByShortCode(code)?.storedState == StoredActivityState.PUBLISHED
            }
            if (!published) return@get call.respond(HttpStatusCode.NotFound)
            val targetUrl = "${call.effectivePublicBaseUrl(ctx)}/r/$code"
            val svg = QrCodeSvg.renderSvg(targetUrl)
            call.respondText(svg, ContentType.Image.SVG)
        }

        // ------------------------------------------------------------------
        // DISCOVER STREAM + 3D XIPU CAMPUS RADAR (DISC-01, DISC-03)
        // ------------------------------------------------------------------
        get("/") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val lang = call.currentSession().lang
            val catParam = call.request.queryParameters["cat"]?.uppercase().orEmpty()
            val zoneParam = call.request.queryParameters["zone"]?.lowercase().orEmpty()
            val openOnly = call.request.queryParameters["open"] == "1"
            val query = call.request.queryParameters["q"]?.trim().orEmpty()
            val expandMap = call.request.queryParameters["map"] == "full"

            val model = ctx.txRunner.inTransaction {
                val now = ctx.clock.instant()
                val clubsById = ctx.clubRepo.findAllActive().associateBy { it.id }
                val emblems = ctx.clubParticipation.emblemPaths(clubsById.keys.toList())
                val myRegs = ctx.regRepo.findByStudent(auth.user.userId)
                val myConfirmedActs = myRegs.filter { it.status == RegistrationStatus.REGISTERED }
                    .mapNotNull { ctx.activityRepo.findById(it.activityId) }

                val allPub = ctx.activityRepo.findAllPublishedAndCancelled()
                val zoneCounts = allPub
                    .filter { it.storedState == StoredActivityState.PUBLISHED }
                    .groupingBy { it.zoneId }
                    .eachCount()

                val (upcoming, started) = allPub.partition { it.startTime >= now }
                val orderedActivities = upcoming.sortedBy { it.startTime } +
                    started.sortedByDescending { it.startTime }
                val followedClubs = ctx.clubParticipation.followedClubs(auth.user.userId)
                val vms = orderedActivities.mapNotNull { act ->
                    val club = clubsById[act.clubId] ?: return@mapNotNull null
                    val vm = buildActivityVm(ctx, act, club, auth, myRegs, myConfirmedActs, lang, now, emblems[club.id])
                    if (catParam.isNotEmpty() && catParam != "ALL" && act.category.name != catParam) return@mapNotNull null
                    if (zoneParam.isNotEmpty() && zoneParam != "all" && act.zoneId != zoneParam) return@mapNotNull null
                    if (openOnly && vm.derivedStatus != "OPEN") return@mapNotNull null
                    if (query.isNotEmpty()) {
                        val hay = "${act.titleEn} ${act.titleZh} ${act.locationEn} ${act.locationZh} ${club.nameEn} ${club.nameZh} ${act.shortCode}".lowercase()
                        if (!hay.contains(query.lowercase())) return@mapNotNull null
                    }
                    vm to (act.clubId in followedClubs)
                }

                val groups = vms.groupBy { it.first.dateLabel to it.first.weekdayLabel }
                    .map { (k, items) ->
                        DateGroupVm(k.first, k.second, items.sortedByDescending { it.second }.map { it.first })
                    }

                val recruitingNews = ctx.newsRepo.findRecent(limit = 30).filter { it.isRecruitment }.map { it.clubId }.toSet()
                val recruitingClubs = clubsById.values
                    .filter { it.recruiting || it.id in recruitingNews }
                    .sortedByDescending { it.id in recruitingNews }
                    .take(5)
                    .toClubViews(lang, ctx)

                val activeLandmark = CAMPUS_LANDMARKS.firstOrNull { it.id == zoneParam }
                val landmarksJson = buildLandmarksJson(zoneCounts)

                mapOf(
                    "groups" to groups,
                    "totalMatching" to vms.size,
                    "selectedCat" to (catParam.ifEmpty { "ALL" }),
                    "selectedZone" to (zoneParam.ifEmpty { "all" }),
                    "openOnly" to openOnly,
                    "searchQuery" to query,
                    "searchQueryEncoded" to query.encodeURLParameter(),
                    "categories" to ActivityCategory.entries,
                    "expandMap" to expandMap,
                    "activeLandmark" to activeLandmark,
                    "activeLandmarkName" to activeLandmark?.displayName(lang),
                    "recruitingClubs" to recruitingClubs,
                    "landmarksJson" to landmarksJson
                )
            }
            call.respondPage(ctx, "discover.peb", "events", model)
        }

        // ------------------------------------------------------------------
        // ACTIVITY DETAIL & SAFE 2-STEP QR CONFIRMATION (DISC-02, REG-02)
        // ------------------------------------------------------------------
        get("/activities/{id}") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val actId = call.parameters["id"].orEmpty()
            renderActivityPage(call, ctx, auth, byShortCode = false, key = actId, qrMode = false)
        }

        get("/r/{shortCode}") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val code = call.parameters["shortCode"]?.trim()?.uppercase().orEmpty()
            renderActivityPage(call, ctx, auth, byShortCode = true, key = code, qrMode = true)
        }

        post("/activities/{id}/register") {
            handleRegistrationPost(call, ctx, byShortCode = false, key = call.parameters["id"].orEmpty())
        }

        post("/r/{shortCode}/confirm") {
            handleRegistrationPost(call, ctx, byShortCode = true, key = call.parameters["shortCode"].orEmpty())
        }

        get("/activities/{id}/poster") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val actId = call.parameters["id"].orEmpty()
            val lang = call.currentSession().lang
            val data = ctx.txRunner.inTransaction {
                val act = ctx.activityRepo.findById(actId) ?: return@inTransaction null
                if (act.storedState != StoredActivityState.PUBLISHED) {
                    return@inTransaction null
                }
                val club = ctx.clubRepo.findById(act.clubId) ?: return@inTransaction null
                val confirmed = ctx.regRepo.countConfirmed(act.id)
                Triple(act, club, confirmed)
            }
            if (data == null) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            val (act, club, confirmed) = data
            call.respondPage(
                ctx,
                "poster.peb",
                "events",
                mapOf(
                    "act" to act,
                    "title" to act.displayTitle(lang),
                    "clubName" to club.displayName(lang),
                    "location" to act.displayLocation(lang),
                    "dateLabel" to act.dateLabel(lang),
                    "spotsLeft" to (act.capacity - confirmed).coerceAtLeast(0),
                    "qrLink" to "${call.effectivePublicBaseUrl(ctx)}/r/${act.shortCode}"
                )
            )
        }

        // ------------------------------------------------------------------
        // 108 SWJTU SOCIETIES DIRECTORY & RECRUITMENT NEWS (CLUB-01, CLUB-02)
        // ------------------------------------------------------------------
        get("/clubs") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val lang = call.currentSession().lang
            val q = call.request.queryParameters["q"]?.trim()
            val recOnly = call.request.queryParameters["recruiting"] == "1"

            val data = ctx.txRunner.inTransaction {
                val clubs = ctx.clubRepo.search(q, null, recOnly).toClubViews(lang, ctx)
                val clubMap = ctx.clubRepo.findAllActive().associateBy { it.id }
                val news = ctx.newsRepo.findRecent(limit = 20).map { n ->
                    val club = clubMap[n.clubId]
                    val linked = n.linkedActivityId?.let { ctx.activityRepo.findById(it) }
                    NewsVm(
                        id = n.id,
                        clubName = club?.displayName(lang) ?: n.clubId,
                        dateShort = n.dateShort,
                        title = n.displayTitle(lang),
                        body = n.displayBody(lang),
                        isRecruitment = n.isRecruitment,
                        linkedActivityId = linked?.id,
                        linkedActivityTitle = linked?.displayTitle(lang)
                    )
                }
                val managedClubs = auth.officerClubIds.mapNotNull { clubMap[it]?.toVm(lang) }
                Triple(clubs, news, managedClubs)
            }
            call.respondPage(
                ctx,
                "clubs.peb",
                "clubs",
                mapOf(
                    "clubs" to data.first,
                    "totalClubs" to data.first.size,
                    "newsList" to data.second,
                    "managedClubs" to data.third,
                    "searchQuery" to q.orEmpty(),
                    "searchQueryEncoded" to q.orEmpty().encodeURLParameter(),
                    "recruitingOnly" to recOnly
                )
            )
        }

        get("/clubs/{id}/membership") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val lang = call.currentSession().lang
            val id = call.parameters["id"].orEmpty()
            val canManage = auth.canManageClub(id)
            val model = ctx.txRunner.inTransaction {
                val club = ctx.clubRepo.findById(id) ?: return@inTransaction null
                val participation = ctx.clubParticipation
                mapOf(
                    "club" to club,
                    "profile" to club.toVm(lang, participation.emblemPaths(listOf(id))[id]),
                    "descriptionZh" to club.displayDesc("zh"),
                    "descriptionEn" to club.displayDesc("en"),
                    "following" to (id in participation.followedClubs(auth.user.userId)),
                    "applicationSubmitted" to participation.hasPendingApplication(id, auth.user.userId),
                    "member" to (id in auth.memberClubIds),
                    "canManageClub" to canManage,
                    "applications" to if (canManage) participation.pending(id) else emptyList(),
                    "officers" to if (canManage) participation.roleAssignments(id, "OFFICER") else emptyList(),
                    "teachers" to if (auth.isAdmin) participation.roleAssignments(id, "TEACHER") else emptyList()
                )
            } ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respondPage(ctx, "club_membership.peb", "clubs", model)
        }

        post("/clubs/{id}/membership") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val id = call.parameters["id"].orEmpty()
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val action = params["action"]
            val outcome = ctx.locks.mutexFor("club:$id").withLock {
                ctx.txRunner.inTransaction {
                    val club = ctx.clubRepo.findById(id) ?: return@inTransaction MutationOutcome.NotFound
                    val currentAuth = ctx.userRepo.resolveRoleContext(auth.user.userId)
                        ?: return@inTransaction MutationOutcome.Forbidden
                    val participation = ctx.clubParticipation
                    val actor = auth.user.userId
                    val student = params["studentId"].orEmpty().trim()
                    when (action) {
                        "follow", "unfollow" -> participation.setFollowing(id, actor, action == "follow")
                        "apply" -> {
                            if (!currentAuth.canRegisterForActivities) return@inTransaction MutationOutcome.Forbidden
                            val pitch = params["pitch"].orEmpty().trim()
                            if (!club.recruiting || id in currentAuth.memberClubIds || pitch.length !in 1..600 ||
                                !participation.apply(id, actor, pitch)) {
                                return@inTransaction MutationOutcome.ValidationFailed("Application unavailable or already submitted", "招新申请不可用或已提交")
                            }
                        }
                        "approve", "reject" -> {
                            if (!currentAuth.canManageClub(id)) return@inTransaction MutationOutcome.Forbidden
                            if (!participation.decide(id, student, action == "approve")) {
                                return@inTransaction MutationOutcome.ValidationFailed("Application already decided", "申请已处理")
                            }
                        }
                        "profile" -> {
                            if (!currentAuth.canManageClub(id)) return@inTransaction MutationOutcome.Forbidden
                            val zh = params["descriptionZh"].orEmpty().trim()
                            val en = params["descriptionEn"].orEmpty().trim()
                            val emblem = params["emblemPath"].orEmpty().trim().ifBlank { null }
                            if (zh.length > 600 || en.length > 600 || (emblem != null &&
                                (!Regex("/assets/(?:[a-zA-Z0-9_-]+/)*[a-zA-Z0-9_-]+\\.(?:png|jpg|jpeg|svg|webp)").matches(emblem) ||
                                    AppContext::class.java.getResource("/static$emblem") == null))) {
                                return@inTransaction MutationOutcome.ValidationFailed("Use an existing local image and descriptions of up to 600 characters", "请使用已有本地图片，简介最多 600 字")
                            }
                            participation.updateProfile(id, zh, en, emblem)
                        }
                        "handover" -> {
                            val role = params["role"]
                            val from = params["from"].orEmpty()
                            if (role != "OFFICER" && role != "TEACHER") return@inTransaction MutationOutcome.Forbidden
                            if (!currentAuth.isAdmin && (role != "OFFICER" || from != actor || !currentAuth.canManageClub(id))) {
                                return@inTransaction MutationOutcome.Forbidden
                            }
                            if (ctx.userRepo.findById(student) == null || !participation.handover(id, role, from, student)) {
                                return@inTransaction MutationOutcome.ValidationFailed("Check the current assignment and the new account", "请检查现任人员和接任账号")
                            }
                            ctx.auditRepo.append(AuditEntry(UUID.randomUUID().toString(), actor, "CLUB_ROLE_HANDOVER",
                                "CLUB", id, "$role: $from -> $student", ctx.clock.instant()))
                        }
                        else -> return@inTransaction MutationOutcome.ValidationFailed("Unknown action", "未知操作")
                    }
                    MutationOutcome.Success()
                }
            }
            val destination = "/clubs/$id/membership"
            if (outcome is MutationOutcome.Success && action in setOf("follow", "unfollow", "apply")) {
                call.respondRedirect(destination, permanent = false)
            } else {
                respondMutationRedirect(call, outcome, destination, "已保存", "Saved")
            }
        }

        post("/clubs/news") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val clubId = params["clubId"].orEmpty()
            if (!auth.canManageClub(clubId)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val title = params["title"]?.trim().orEmpty()
            val body = params["body"]?.trim().orEmpty()
            val activityCode = params["activityCode"].orEmpty().trim()
            val isRec = params["isRecruitment"] == "on"
            if (title.isNotBlank() && body.isNotBlank()) {
                val (localizedTitle, localizedBody) = ctx.contentTranslator.localize(
                    listOf(title.take(80), body.take(5000)), listOf(160, 5000)
                )
                val posted = ctx.locks.mutexFor("club:$clubId").withLock {
                    ctx.txRunner.inTransaction {
                        if (ctx.clubRepo.findById(clubId) == null) return@inTransaction false
                        val now = ctx.clock.instant()
                        val last = ctx.newsRepo.findRecent(clubId, limit = 1).firstOrNull()
                        if (last != null && last.publishedAt.plusSeconds(60) > now) return@inTransaction false
                        val linked = if (activityCode.isBlank()) null else {
                            ctx.activityRepo.findByShortCode(activityCode)?.takeIf {
                                it.clubId == clubId && it.storedState == StoredActivityState.PUBLISHED
                            } ?: return@inTransaction false
                        }
                        ctx.newsRepo.insert(
                            NewsPost(
                                id = "news-${UUID.randomUUID().toString().take(8)}",
                                clubId = clubId,
                                titleEn = localizedTitle.en,
                                titleZh = localizedTitle.zh,
                                bodyEn = localizedBody.en,
                                bodyZh = localizedBody.zh,
                                isRecruitment = isRec,
                                linkedActivityId = linked?.id,
                                publishedAt = now
                            )
                        )
                        true
                    }
                }
                if (!posted) {
                    val session = call.currentSession()
                    call.sessions.set(session.copy(flash = if (session.lang == "zh") "请检查活动编号，或稍后再发布公告" else "Check the event code or wait before posting again"))
                }
            }
            call.respondRedirect("/clubs", permanent = false)
        }

        // ------------------------------------------------------------------
        // REGISTERED ACTIVITIES · PASS WALLET & .ICS (MY-01, MY-02, MY-03)
        // ------------------------------------------------------------------
        get("/passes") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            if (!auth.canRegisterForActivities) return@get call.respond(HttpStatusCode.Forbidden)
            val lang = call.currentSession().lang
            val passes = ctx.txRunner.inTransaction {
                val regs = ctx.regRepo.findByStudent(auth.user.userId)
                    .filter { it.status != RegistrationStatus.CANCELLED_BY_STUDENT }
                val activities = regs.mapNotNull { ctx.activityRepo.findById(it.activityId) }.associateBy { it.id }
                val clubIds = activities.values.map { it.clubId }.distinct()
                val clubs = clubIds.mapNotNull { ctx.clubRepo.findById(it) }.associateBy { it.id }
                val emblems = ctx.clubParticipation.emblemPaths(clubIds)
                regs.mapNotNull { reg ->
                    val act = activities[reg.activityId] ?: return@mapNotNull null
                    val club = clubs[act.clubId] ?: return@mapNotNull null
                    PassVm(
                        regId = reg.id,
                        refCode = reg.refCode,
                        status = reg.status.name,
                        statusLabel = UiBundle.registrationStatusLabel(reg.status, lang),
                        studentId = reg.studentId,
                        activityId = act.id,
                        shortCode = act.shortCode,
                        title = act.displayTitle(lang),
                        clubName = club.displayName(lang),
                        clubAvatar = club.toAvatar(emblems[club.id]),
                        dateLabel = act.dateLabel(lang),
                        startHhMm = act.startHhMm,
                        endHhMm = act.endHhMm,
                        location = act.displayLocation(lang),
                        prevLocation = act.displayPrevLocation(lang)
                    )
                }
            }
            call.respondPage(ctx, "passes.peb", "passes", mapOf("passes" to passes))
        }

        post("/passes/{regId}/reminders") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val regId = call.parameters["regId"].orEmpty()
            val toggle = params["toggleOffset"].orEmpty()
            val current = ctx.txRunner.inTransaction { ctx.regRepo.findById(regId) }
            if (current == null) {
                call.respond(HttpStatusCode.NotFound)
                return@post
            }
            if (current.studentId != auth.user.userId) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val updated = if (toggle in current.reminderOffsets) {
                current.reminderOffsets - toggle
            } else {
                (current.reminderOffsets + toggle).distinct().take(3)
            }
            ctx.registrationService.updateReminders(regId, auth.user.userId, updated)
            call.respondRedirect("/passes", permanent = false)
        }

        post("/passes/{regId}/cancel") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val regId = call.parameters["regId"].orEmpty()
            val fromDetail = params["returnToActivity"] == "1"
            val res = ctx.registrationService.cancelByStudent(regId, auth.user.userId)
            if (res == MutationOutcome.Forbidden) return@post call.respond(HttpStatusCode.Forbidden)
            if (res == MutationOutcome.NotFound) return@post call.respond(HttpStatusCode.NotFound)

            val session = call.currentSession()
            if (res is MutationOutcome.ValidationFailed) {
                call.sessions.set(session.copy(flash = if (session.lang == "zh") res.messageZh else res.messageEn))
            }
            val activityId = if (fromDetail) {
                ctx.txRunner.inTransaction { ctx.regRepo.findById(regId)?.activityId }
            } else null
            call.respondRedirect(activityId?.let { "/activities/$it" } ?: "/passes", permanent = false)
        }

        get("/passes/{regId}/check-in.svg") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val regId = call.parameters["regId"].orEmpty()
            val code = ctx.txRunner.inTransaction {
                ctx.regRepo.findById(regId)
                    ?.takeIf { it.studentId == auth.user.userId && it.status == RegistrationStatus.REGISTERED }
                    ?.refCode
            } ?: return@get call.respond(HttpStatusCode.NotFound)
            call.response.headers.append(HttpHeaders.CacheControl, "private, no-store")
            call.respondText(QrCodeSvg.renderSvg(code), ContentType.Image.SVG)
        }

        get("/passes/{regId}/calendar.ics") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val regId = call.parameters["regId"].orEmpty()
            val lang = call.currentSession().lang
            val pair = ctx.txRunner.inTransaction {
                val reg = ctx.regRepo.findById(regId) ?: return@inTransaction null
                if (reg.studentId != auth.user.userId) return@inTransaction "FORBIDDEN" to null
                val act = ctx.activityRepo.findById(reg.activityId) ?: return@inTransaction null
                reg to act
            }
            if (pair == null) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            if (pair.first == "FORBIDDEN") {
                call.respond(HttpStatusCode.Forbidden)
                return@get
            }
            val reg = pair.first as Registration
            val act = pair.second!!
            val ics = CalendarIcsCodec.formatEventIcs(act, reg, lang, ctx.clock.instant())
            call.response.headers.append(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "SWJTU-${reg.refCode}.ics").toString()
            )
            call.respondText(ics, ContentType("text", "calendar"))
        }

        // ------------------------------------------------------------------
        // ORGANIZER LIVE OPERATIONS & STUDIO (MGMT-01..04, ACT-01..02)
        // ------------------------------------------------------------------
        get("/admin") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            if (!auth.isAdmin) return@get call.respond(HttpStatusCode.Forbidden)
            val model = ctx.txRunner.inTransaction {
                val ids = ctx.clubRepo.findAllActive().map { it.id }.toSet()
                val activities = ctx.activityRepo.findByClubIds(ids)
                mapOf(
                    "clubCount" to ids.size,
                    "publishedCount" to activities.count { it.storedState == StoredActivityState.PUBLISHED },
                    "pendingCount" to activities.count { it.storedState == StoredActivityState.PENDING_REVIEW },
                    "auditEntries" to ctx.auditRepo.findRecent(limit = 12).map {
                        mapOf(
                            "action" to it.action,
                            "actorId" to it.actorId,
                            "targetId" to it.targetId,
                            "timestamp" to it.createdAt.atZone(CAMPUS_ZONE)
                                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                        )
                    }
                )
            }
            call.respondPage(ctx, "admin.peb", "admin", model)
        }

        get("/manage") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            if (!auth.isOfficer && !auth.isAdmin) {
                call.respond(HttpStatusCode.Forbidden)
                return@get
            }
            val lang = call.currentSession().lang
            val selectedRosterId = call.request.queryParameters["roster"]
            val data = ctx.txRunner.inTransaction {
                val now = ctx.clock.instant()
                val clubMap = ctx.clubRepo.findAllActive().associateBy { it.id }
                val managedIds = if (auth.isAdmin) clubMap.keys else auth.officerClubIds
                val acts = ctx.activityRepo.findByClubIds(managedIds).mapNotNull { act ->
                    val club = clubMap[act.clubId] ?: return@mapNotNull null
                    buildActivityVm(ctx, act, club, auth, emptyList(), emptyList(), lang, now)
                }
                val managedClubs = managedIds.mapNotNull { clubMap[it]?.toVm(lang) }
                val roster = if (!selectedRosterId.isNullOrBlank()) {
                    val targetAct = ctx.activityRepo.findById(selectedRosterId)
                    if (targetAct != null && auth.canManageClub(targetAct.clubId)) {
                        ctx.regRepo.findByActivity(selectedRosterId)
                    } else emptyList()
                } else emptyList()
                val attendance = ctx.attendanceRepo.findForRegistrations(roster.map { it.id })
                Triple(acts, managedClubs, roster.map {
                    mapOf("refCode" to it.refCode, "studentNameZh" to it.studentNameZh,
                        "studentId" to it.studentId, "status" to UiBundle.registrationStatusLabel(it.status, lang),
                        "checkedIn" to attendance.containsKey(it.id))
                })
            }
            call.respondPage(
                ctx,
                "manage.peb",
                "manage",
                mapOf(
                    "managedActivities" to data.first,
                    "managedClubs" to data.second,
                    "rosterList" to data.third,
                    "selectedRosterId" to selectedRosterId,
                    "vibeOptions" to VibeTheme.entries,
                    "categories" to ActivityCategory.entries,
                    "landmarks" to CAMPUS_LANDMARKS
                )
            )
        }

        post("/manage/activities") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val clubId = params["clubId"].orEmpty()
            if (!auth.canManageClub(clubId)) {
                call.respond(HttpStatusCode.Forbidden)
                return@post
            }
            val saveAsDraft = params["action"] == "draft"
            val nowZoned = ctx.clock.instant().atZone(CAMPUS_ZONE)
            val start = parseLocalDateTimeOrDefault(params["startTime"], nowZoned.plusDays(7).withHour(19).withMinute(0).toLocalDateTime())
            val end = parseLocalDateTimeOrDefault(params["endTime"], start.plusHours(2))
            val deadline = parseLocalDateTimeOrDefault(params["deadline"], start.minusHours(12))

            val res = ctx.activityService.createActivity(
                auth,
                ActivityService.CreateCommand(
                    clubId = clubId,
                    title = params["title"].orEmpty(),
                    category = runCatching { ActivityCategory.valueOf(params["category"].orEmpty()) }.getOrDefault(ActivityCategory.TECH),
                    vibe = VibeTheme.fromId(params["vibe"]),
                    zoneId = params["zoneId"].orEmpty(),
                    location = params["location"].orEmpty(),
                    startTime = start.atZone(CAMPUS_ZONE).toInstant(),
                    endTime = end.atZone(CAMPUS_ZONE).toInstant(),
                    deadline = deadline.atZone(CAMPUS_ZONE).toInstant(),
                    capacity = params["capacity"]?.toIntOrNull() ?: 45,
                    requirements = params["requirements"].orEmpty(),
                    intro = params["intro"].orEmpty(),
                    saveAsDraft = saveAsDraft
                )
            )
            val s = call.currentSession()
            res.fold(
                onSuccess = { act ->
                    val msg = if (s.lang == "zh") {
                        if (saveAsDraft) "草稿已保存 · ${act.shortCode}" else "已送交审核 · ${act.shortCode}"
                    } else {
                        if (saveAsDraft) "Draft saved · ${act.shortCode}" else "Submitted · ${act.shortCode}"
                    }
                    call.sessions.set(s.copy(flash = msg))
                },
                onFailure = { err ->
                    call.sessions.set(s.copy(flash = err.message ?: "Validation failed"))
                }
            )
            call.respondRedirect("/manage", permanent = false)
        }

        post("/manage/activities/{id}/edit") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val start = parseLocalDateTimeOrDefault(params["start"], LocalDateTime.MIN)
            val end = parseLocalDateTimeOrDefault(params["end"], LocalDateTime.MIN)
            val deadline = parseLocalDateTimeOrDefault(params["deadline"], LocalDateTime.MIN)
            val outcome = ctx.activityService.editDraft(auth, call.parameters["id"].orEmpty(),
                params["title"].orEmpty().trim(), params["location"].orEmpty().trim(),
                params["requirements"].orEmpty().trim(), params["intro"].orEmpty().trim(), call.currentSession().lang,
                start.atZone(CAMPUS_ZONE).toInstant(), end.atZone(CAMPUS_ZONE).toInstant(),
                deadline.atZone(CAMPUS_ZONE).toInstant(), params["capacity"]?.toIntOrNull() ?: 0)
            respondMutationRedirect(call, outcome, "/manage", "已保存修改", "Changes saved")
        }

        post("/manage/activities/{id}/submit") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            respondMutationRedirect(call, ctx.activityService.submitDraft(auth, call.parameters["id"].orEmpty()), "/manage", "已送审", "Submitted")
        }

        post("/manage/activities/{id}/capacity") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val delta = params["delta"]?.toIntOrNull() ?: 2
            val res = ctx.activityService.increaseCapacity(auth, call.parameters["id"].orEmpty(), delta)
            val zhMsg = if (res is MutationOutcome.Success && res.promotedCount > 0) "已扩容 · 候补自动转正 ${res.promotedCount} 人" else "已扩充名额"
            val enMsg = if (res is MutationOutcome.Success && res.promotedCount > 0) "Expanded · ${res.promotedCount} promoted" else "Seats added"
            respondMutationRedirect(call, res, "/manage", zhMsg, enMsg)
        }

        post("/manage/activities/{id}/deadline") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            respondMutationRedirect(call, ctx.activityService.extendDeadlineHours(auth, call.parameters["id"].orEmpty(), 48), "/manage", "截止已顺延", "Deadline extended")
        }

        post("/manage/activities/{id}/venue") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val loc = params["newLocation"].orEmpty()
            respondMutationRedirect(call, ctx.activityService.changeLocation(auth, call.parameters["id"].orEmpty(), loc), "/manage", "地点已更新并通知参与者", "Venue updated")
        }

        post("/manage/activities/{id}/reschedule") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val start = runCatching { LocalDateTime.parse(params["start"].orEmpty()) }.getOrNull()
            val end = runCatching { LocalDateTime.parse(params["end"].orEmpty()) }.getOrNull()
            val outcome = if (start == null || end == null) {
                MutationOutcome.ValidationFailed("Enter valid start and end times", "请输入有效的开始和结束时间")
            } else {
                ctx.activityService.rescheduleActivity(auth, call.parameters["id"].orEmpty(),
                    start.atZone(CAMPUS_ZONE).toInstant(), end.atZone(CAMPUS_ZONE).toInstant())
            }
            respondMutationRedirect(call, outcome, "/manage", "时间已更新并通知参与者", "Schedule updated and participants notified")
        }

        post("/manage/activities/{id}/cancel") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val reason = params["reason"].orEmpty()
            respondMutationRedirect(call, ctx.activityService.cancelActivity(auth, call.parameters["id"].orEmpty(), reason), "/manage", "活动已取消", "Cancelled")
        }

        post("/manage/activities/{id}/theme") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val id = call.parameters["id"].orEmpty()
            val vibe = VibeTheme.fromId(params["vibe"])
            respondMutationRedirect(call, ctx.activityService.updateTheme(auth, id, vibe), "/activities/$id", "主题已更新", "Theme updated")
        }

        post("/manage/activities/{id}/attendance") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val actId = call.parameters["id"].orEmpty()
            val code = params["refCode"].orEmpty().trim()
            val undo = params["action"] == "undo"
            val status = ctx.locks.mutexFor(actId).withLock {
                ctx.txRunner.inTransaction {
                    val activity = ctx.activityRepo.findById(actId)
                        ?: return@inTransaction HttpStatusCode.NotFound
                    if (!auth.canManageClub(activity.clubId)) return@inTransaction HttpStatusCode.Forbidden
                    val now = ctx.clock.instant()
                    if (activity.storedState != StoredActivityState.PUBLISHED ||
                        (!undo && (now < activity.startTime || now >= activity.endTime))) {
                        return@inTransaction HttpStatusCode.Conflict
                    }
                    val registration = ctx.regRepo.findByActivity(actId).firstOrNull {
                        it.refCode.equals(code, ignoreCase = true) && it.status == RegistrationStatus.REGISTERED
                    } ?: return@inTransaction HttpStatusCode.NotFound
                    if (undo) ctx.attendanceRepo.undoCheckIn(registration.id)
                    else ctx.attendanceRepo.checkIn(registration.id, now)
                    HttpStatusCode.OK
                }
            }
            if (status == HttpStatusCode.Forbidden) return@post call.respond(status)
            val lang = call.currentSession().lang
            val message = when (status) {
                HttpStatusCode.OK -> if (undo) "签到已撤销" to "Check-in removed" else "已签到" to "Checked in"
                HttpStatusCode.Conflict -> "仅活动进行期间可以签到" to "Check-in is available during the event"
                else -> "未找到此活动的有效通行证" to "No valid pass found for this event"
            }
            call.sessions.set(call.currentSession().copy(flash = if (lang == "zh") message.first else message.second))
            call.respondRedirect("/manage?roster=$actId")
        }

        get("/manage/activities/{id}/roster.csv") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val actId = call.parameters["id"].orEmpty()
            val csvPayload = ctx.txRunner.inTransaction {
                val act = ctx.activityRepo.findById(actId) ?: return@inTransaction null
                if (!auth.canManageClub(act.clubId) && !auth.canReviewClub(act.clubId)) {
                    return@inTransaction "FORBIDDEN" to ""
                }
                val regs = ctx.regRepo.findByActivity(actId)
                val attendance = ctx.attendanceRepo.findForRegistrations(regs.map { it.id })
                val rows = regs.map {
                    listOf(it.refCode, it.studentId, it.studentNameZh, it.collegeZh, it.status.name,
                        it.createdFormatted, attendance[it.id]?.toString().orEmpty())
                }
                val csv = SafeCsvCodec.encodeWithBom(
                    listOf("RefCode", "StudentID", "Name", "College", "Status", "RegisteredAt", "CheckedInAt"),
                    rows
                )
                act.shortCode to csv
            }
            if (csvPayload == null) return@get call.respond(HttpStatusCode.NotFound)
            if (csvPayload.first == "FORBIDDEN") return@get call.respond(HttpStatusCode.Forbidden)

            call.response.headers.append(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "Roster-${csvPayload.first}.csv").toString()
            )
            call.respondText(csvPayload.second, ContentType.Text.CSV.withCharset(Charsets.UTF_8))
        }

        // ------------------------------------------------------------------
        // ASSIGNED TEACHER SPLIT-PANE REVIEW WORKBENCH (REV-01, REV-02)
        // ------------------------------------------------------------------
        get("/review") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            if (!auth.isTeacher && !auth.isAdmin) {
                call.respond(HttpStatusCode.Forbidden)
                return@get
            }
            val lang = call.currentSession().lang
            val selectedId = call.request.queryParameters["selected"]
            val showReviewed = call.request.queryParameters["status"] == "reviewed"
            val data = ctx.txRunner.inTransaction {
                val now = ctx.clock.instant()
                val clubMap = ctx.clubRepo.findAllActive().associateBy { it.id }
                val assigned = if (auth.isAdmin) clubMap.keys else auth.assignedClubIds
                val queue = if (showReviewed) emptyList() else ctx.activityRepo.findPendingByClubIds(assigned).mapNotNull { act ->
                    val club = clubMap[act.clubId] ?: return@mapNotNull null
                    buildActivityVm(ctx, act, club, auth, emptyList(), emptyList(), lang, now)
                }
                val active = queue.firstOrNull { it.id == selectedId } ?: queue.firstOrNull()
                val reviewed = if (!showReviewed) emptyList() else ctx.activityRepo.findByClubIds(assigned)
                    .filter { it.storedState in setOf(StoredActivityState.PUBLISHED, StoredActivityState.RETURNED, StoredActivityState.CANCELLED) }
                    .map {
                        mapOf(
                            "id" to it.id,
                            "title" to it.displayTitle(lang),
                            "state" to it.storedState.name,
                            "canTakeDown" to (it.storedState == StoredActivityState.PUBLISHED && it.endTime > now)
                        )
                    }
                Triple(queue, active, reviewed)
            }
            call.respondPage(
                ctx,
                "review.peb",
                "review",
                mapOf("reviewQueue" to data.first, "activeReview" to data.second,
                    "reviewedActivities" to data.third, "showReviewed" to showReviewed)
            )
        }

        post("/review/{id}/takedown") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val outcome = ctx.activityService.cancelActivity(auth, call.parameters["id"].orEmpty(),
                params["reason"].orEmpty(), emergency = true)
            respondMutationRedirect(call, outcome, "/review", "活动已紧急下架", "Activity taken down")
        }

        post("/review/{id}/approve") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            respondMutationRedirect(call, ctx.activityService.approve(auth, call.parameters["id"].orEmpty()), "/review", "已通过并签发二维码", "Approved & QR active")
        }

        post("/review/{id}/return") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            val reason = params["reason"].orEmpty()
            respondMutationRedirect(call, ctx.activityService.returnForRevision(auth, call.parameters["id"].orEmpty(), reason), "/review", "已退回修改", "Returned")
        }

        // ------------------------------------------------------------------
        // NOTIFICATIONS CENTER (NOTI-01)
        // ------------------------------------------------------------------
        get("/notifications") {
            val auth = call.requireSignedIn(ctx) ?: return@get
            val lang = call.currentSession().lang
            val items = ctx.txRunner.inTransaction {
                ctx.notiRepo.findByRecipient(auth.user.userId).map {
                    NotificationVm(
                        id = it.id,
                        title = it.displayTitle(lang),
                        body = it.displayBody(lang),
                        timeShort = it.timeShort,
                        unread = it.unread,
                        targetUrl = it.activityId?.let { id ->
                            when (it.type) {
                                "REVIEW_REQUESTED" -> "/review?selected=$id"
                                "REVIEW_RETURNED" -> "/manage"
                                else -> "/activities/$id"
                            }
                        }
                    )
                }
            }
            call.respondPage(ctx, "notifications.peb", "notifications", mapOf("notifications" to items))
        }

        post("/notifications/read-all") {
            val auth = call.requireSignedIn(ctx) ?: return@post
            val params = call.receiveParameters()
            if (!call.verifyCsrf(params)) return@post call.respond(HttpStatusCode.Forbidden)
            ctx.txRunner.inTransaction { ctx.notiRepo.markAllRead(auth.user.userId) }
            call.respondRedirect("/notifications", permanent = false)
        }
    }
}

private suspend fun renderActivityPage(
    call: ApplicationCall,
    ctx: AppContext,
    auth: UserRoleContext,
    byShortCode: Boolean,
    key: String,
    qrMode: Boolean
) {
    val lang = call.currentSession().lang
    val vm = ctx.txRunner.inTransaction {
        val now = ctx.clock.instant()
        val act = if (byShortCode) ctx.activityRepo.findByShortCode(key) else ctx.activityRepo.findById(key)
        if (act == null) return@inTransaction null
        val visible = act.storedState == StoredActivityState.PUBLISHED ||
            act.storedState == StoredActivityState.CANCELLED ||
            (!byShortCode && auth.canManageClub(act.clubId))
        if (!visible) return@inTransaction null
        val club = ctx.clubRepo.findById(act.clubId) ?: return@inTransaction null
        val myRegs = ctx.regRepo.findByStudent(auth.user.userId)
        val myConfirmed = myRegs.filter { it.status == RegistrationStatus.REGISTERED }
            .mapNotNull { ctx.activityRepo.findById(it.activityId) }
        buildActivityVm(ctx, act, club, auth, myRegs, myConfirmed, lang, now) to auth.canManageClub(act.clubId)
    }
    if (vm == null) {
        call.respond(HttpStatusCode.NotFound)
        return
    }
    call.respondPage(
        ctx,
        "activity_detail.peb",
        "events",
        mapOf(
            "item" to vm.first,
            "canManageThis" to vm.second,
            "qrMode" to qrMode,
            "vibeOptions" to VibeTheme.entries
        )
    )
}

private suspend fun handleRegistrationPost(
    call: ApplicationCall,
    ctx: AppContext,
    byShortCode: Boolean,
    key: String
) {
    val auth = call.requireSignedIn(ctx) ?: return
    if (!auth.canRegisterForActivities) return call.respond(HttpStatusCode.Forbidden)
    val params = call.receiveParameters()
    if (!call.verifyCsrf(params)) {
        call.respond(HttpStatusCode.Forbidden)
        return
    }
    val act = ctx.txRunner.inTransaction {
        if (byShortCode) ctx.activityRepo.findByShortCode(key) else ctx.activityRepo.findById(key)
    }
    if (act == null) {
        call.respond(HttpStatusCode.NotFound)
        return
    }
    val outcome = ctx.registrationService.register(act.id, auth.user.userId)
    val sess = call.currentSession()
    val msg = when (outcome) {
        is RegistrationOutcome.Confirmed ->
            "${UiBundle.registrationStatusLabel(outcome.registration.status, sess.lang)} · ${outcome.registration.refCode}"
        is RegistrationOutcome.Waitlisted ->
            "${UiBundle.registrationStatusLabel(outcome.registration.status, sess.lang)} #${outcome.queuePosition}"
        is RegistrationOutcome.AlreadyRegistered ->
            "${UiBundle.registrationStatusLabel(outcome.existing.status, sess.lang)} · ${outcome.existing.refCode}"
        is RegistrationOutcome.Ineligible ->
            if (sess.lang == "zh") outcome.reasonZh else outcome.reasonEn
        RegistrationOutcome.DeadlinePassed ->
            if (sess.lang == "zh") "报名已截止" else "Registration closed"
        RegistrationOutcome.NotPublishedOrCancelled ->
            if (sess.lang == "zh") "活动当前不可报名" else "Unavailable"
    }
    val returnToDialog = !byShortCode && params["presentation"] == "activity-dialog"
    val hasPass = outcome is RegistrationOutcome.Confirmed || outcome is RegistrationOutcome.Waitlisted
    if (!returnToDialog || (!hasPass && outcome !is RegistrationOutcome.AlreadyRegistered)) {
        call.sessions.set(sess.copy(flash = msg))
    }
    val dest = if (hasPass && !returnToDialog) "/passes" else "/activities/${act.id}"
    call.respondRedirect(dest, permanent = false)
}

private suspend fun respondMutationRedirect(
    call: ApplicationCall,
    outcome: MutationOutcome,
    redirectPath: String,
    okZh: String,
    okEn: String
) {
    when (outcome) {
        MutationOutcome.Forbidden -> call.respond(HttpStatusCode.Forbidden)
        MutationOutcome.NotFound -> call.respond(HttpStatusCode.NotFound)
        is MutationOutcome.ValidationFailed -> {
            val s = call.currentSession()
            call.sessions.set(s.copy(flash = if (s.lang == "zh") outcome.messageZh else outcome.messageEn))
            call.respondRedirect(redirectPath, permanent = false)
        }
        is MutationOutcome.Success -> {
            val s = call.currentSession()
            call.sessions.set(s.copy(flash = if (s.lang == "zh") okZh else okEn))
            call.respondRedirect(redirectPath, permanent = false)
        }
    }
}

private fun buildActivityVm(
    ctx: AppContext,
    act: Activity,
    club: Club,
    auth: UserRoleContext,
    myRegs: List<Registration>,
    myConfirmedActs: List<Activity>,
    lang: String,
    now: java.time.Instant,
    emblemPath: String? = null
): ActivityCardVm {
    val confirmed = ctx.regRepo.countConfirmed(act.id)
    val waitlist = ctx.regRepo.findWaitlistOrdered(act.id)
    val derived = ActivityLifecycle.deriveStatus(act, confirmed, now)
    val myReg = myRegs.firstOrNull {
        it.activityId == act.id && (it.status == RegistrationStatus.REGISTERED || it.status == RegistrationStatus.WAITLISTED)
    }
    val wlPos = if (myReg?.status == RegistrationStatus.WAITLISTED) {
        waitlist.indexOfFirst { it.id == myReg.id } + 1
    } else 0
    val conflict = if (myReg == null) ScheduleConflictDetector.findOverlappingActivity(act, myConfirmedActs) else null
    val elig = EligibilityEvaluator.evaluate(auth.user, act.eligibility, act.clubId in auth.memberClubIds)

    return ActivityCardVm(
        id = act.id,
        shortCode = act.shortCode,
        title = act.displayTitle(lang),
        clubName = club.displayName(lang),
        clubAvatar = club.toAvatar(emblemPath),
        location = act.displayLocation(lang),
        prevLocation = act.displayPrevLocation(lang),
        zoneId = act.zoneId,
        coverPath = act.coverPath,
        startHhMm = act.startHhMm,
        endHhMm = act.endHhMm,
        monthShort = act.monthShort,
        dayNum = act.dayNum,
        dateLabel = act.dateLabel(lang),
        weekdayLabel = act.weekdayLabel(lang),
        deadlineFormatted = act.deadlineFormatted,
    draftStart = act.startTime.atZone(CAMPUS_ZONE).toLocalDateTime().toString(),
    draftEnd = act.endTime.atZone(CAMPUS_ZONE).toLocalDateTime().toString(),
    draftDeadline = act.registrationDeadline.atZone(CAMPUS_ZONE).toLocalDateTime().toString(),
        capacity = act.capacity,
        confirmedCount = confirmed,
        spotsLeft = (act.capacity - confirmed).coerceAtLeast(0),
        waitlistedCount = waitlist.size,
        derivedStatus = derived.name,
        storedState = act.storedState.name,
        myStatus = myReg?.status?.name.orEmpty(),
        cancelRegistrationId = myReg?.id?.takeIf {
            act.storedState == StoredActivityState.PUBLISHED && now < act.registrationDeadline && now < act.startTime
        },
        myRefCode = myReg?.refCode.orEmpty(),
        myWaitlistPos = wlPos,
        hasConflict = conflict != null,
        conflictTitle = conflict?.let { "${it.startHhMm} ${it.displayTitle(lang)}" }.orEmpty(),
        eligible = elig.eligible,
        ineligReason = if (lang == "zh") elig.reasonZh else elig.reasonEn,
        intro = act.displayIntro(lang),
        reqText = act.displayReq(lang),
        returnReason = act.returnReason,
        vibe = act.vibe
    )
}

private fun List<Club>.toClubViews(lang: String, ctx: AppContext): List<ClubVm> {
    val emblems = ctx.clubParticipation.emblemPaths(map { it.id })
    return map { it.toVm(lang, emblems[it.id]) }
}

private fun Club.toAvatar(emblemPath: String?) = ClubAvatarVm(
    code = code,
    colorHex = if (id.startsWith("club-swjtu-")) {
        when (category) {
            ActivityCategory.TECH -> "#275b9b"
            ActivityCategory.ARTS -> "#8b3a73"
            ActivityCategory.SPORTS -> "#a3422a"
            ActivityCategory.LITERATURE -> "#6251a2"
            ActivityCategory.VOLUNTEER -> "#137868"
        }
    } else colorHex,
    icon = when (id) {
        "club-acm" -> "terminal"
        "club-robotics" -> "robot"
        "club-yangyin" -> "music"
        "club-trans" -> "rail"
        "club-math" -> "calculator"
        "club-bball" -> "basketball"
        else -> when (category) {
            ActivityCategory.TECH -> "terminal"
            ActivityCategory.ARTS -> "palette"
            ActivityCategory.SPORTS -> "trophy"
            ActivityCategory.LITERATURE -> "book"
            ActivityCategory.VOLUNTEER -> "heart"
        }
    },
    emblemPath = emblemPath?.takeIf { AppContext::class.java.getResource("/static$it") != null }
)

private fun Club.toVm(lang: String, emblemPath: String? = null) = ClubVm(
    id = id,
    code = code,
    avatar = toAvatar(emblemPath),
    name = displayName(lang),
    categoryName = if (lang == "zh") category.labelZh else category.labelEn,
    rankTag = displayRank(lang),
    rankStyle = when (rankTagEn) {
        "Top 10" -> "top"
        "5-Star" -> "five-star"
        "Star Club" -> "star"
        else -> "registered"
    },
    advisorUnit = displayAdvisor(lang),
    desc = displayDesc(lang),
    membersCount = membersCount,
    recruiting = recruiting,
    recruitNote = displayRecruitNote(lang)
)

private fun buildLandmarksJson(counts: Map<String, Int>): String {
    val entries = CAMPUS_LANDMARKS.joinToString(",") { lm ->
        val c = counts[lm.id] ?: 0
        """{"id":"${lm.id}","code":"${lm.code}","nameEn":"${lm.nameEn}","nameZh":"${lm.nameZh}","count":$c}"""
    }
    return "[$entries]"
}

private fun parseLocalDateTimeOrDefault(raw: String?, fallback: LocalDateTime): LocalDateTime {
    if (raw.isNullOrBlank()) return fallback
    return runCatching { LocalDateTime.parse(raw.trim()) }.getOrDefault(fallback)
}

private fun ApplicationCall.effectivePublicBaseUrl(ctx: AppContext): String {
    if (!System.getenv("PUBLIC_BASE_URL").isNullOrBlank()) return ctx.publicBaseUrl
    val fwdHost = request.headers["X-Forwarded-Host"] ?: request.headers[HttpHeaders.Host]
    val fwdProto = request.headers["X-Forwarded-Proto"] ?: "http"
    if (!fwdHost.isNullOrBlank() && !fwdHost.startsWith("localhost") && !fwdHost.startsWith("127.0.0.1")) {
        return "$fwdProto://$fwdHost"
    }
    return ctx.publicBaseUrl
}
