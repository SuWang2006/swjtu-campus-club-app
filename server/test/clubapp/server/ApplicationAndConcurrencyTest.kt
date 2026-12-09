package clubapp.server

import clubapp.domain.codec.PasswordHasher
import clubapp.domain.model.*
import clubapp.domain.service.ActivityService
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.time.Instant

@Suppress("unused")
class ApplicationAndConcurrencyTest : FreeSpec({

    "Approving an activity publishes the original text without translation" {
        testApplication {
            lateinit var ctx: AppContext
            application { ctx = testModule() }
            startApplication()

            val (officer, teacher) = ctx.txRunner.inTransaction {
                ctx.userRepo.resolveRoleContext("ACM-001")!! to ctx.userRepo.resolveRoleContext("T-00891")!!
            }
            val now = ctx.clock.instant()
            val created = ctx.activityService.createActivity(officer, ActivityService.CreateCommand(
                clubId = "club-acm", title = "校园摄影活动", category = ActivityCategory.TECH,
                vibe = VibeTheme.entries.first(), zoneId = "x3", location = "图书馆",
                startTime = now.plusSeconds(7200), endTime = now.plusSeconds(10800),
                deadline = now.plusSeconds(3600), capacity = 20, requirements = "全校学生",
                intro = "欢迎参加校园摄影活动。", saveAsDraft = false
            )).getOrThrow()
            created.storedState shouldBe StoredActivityState.PENDING_REVIEW
            created.titleEn shouldBe created.titleZh

            ctx.activityService.approve(teacher, created.id)
            val saved = ctx.txRunner.inTransaction { ctx.activityRepo.findById(created.id)!! }
            saved.storedState shouldBe StoredActivityState.PUBLISHED
            saved.displayTitle("zh") shouldBe "校园摄影活动"
            saved.displayTitle("en") shouldBe saved.displayTitle("zh")
            saved.introEn shouldBe saved.introZh
        }
    }

    fun extractCsrf(html: String): String {
        val doc = Jsoup.parse(html)
        val input = doc.selectFirst("input[name=_csrf]")
        input shouldNotBe null
        return input!!.attr("value")
    }

    "Safe 2-step QR flow: unauthenticated GET /r/{code} redirects through SSO and never mutates on GET" {
        testApplication {
            lateinit var ctx: AppContext
            application { ctx = testModule() }

            val client = createClient {
                followRedirects = false
                install(HttpCookies)
            }

            // 1. Unauthenticated scan of ACM-9041 redirects to /login with encoded returnTo
            val scanResp = client.get("/r/ACM-9041")
            scanResp.status shouldBe HttpStatusCode.Found
            scanResp.headers[HttpHeaders.Location] shouldBe "/login?returnTo=%2Fr%2FACM-9041"

            // 2. Open-redirect attempts are sanitized to root "/"
            sanitizeReturnPath("https://evil.example/phish") shouldBe "/"
            sanitizeReturnPath("//evil.example") shouldBe "/"

            // 3. Sign in as the Year-2 SWJTU-Leeds demo student (2024116952).
            val loginPost = client.submitForm(
                url = "/login",
                formParameters = parameters {
                    append("userId", "2024116952")
                    append("password", "swjtu123")
                    append("returnTo", "/r/ACM-9041")
                }
            )
            loginPost.status shouldBe HttpStatusCode.Found
            loginPost.headers[HttpHeaders.Location] shouldBe "/r/ACM-9041"

            // 4. Follow landing GET /r/ACM-9041 -> renders confirmation view WITHOUT registering yet
            val landing = client.get("/r/ACM-9041")
            landing.status shouldBe HttpStatusCode.OK
            val landingHtml = landing.bodyAsText()
            landingHtml shouldContain "ACM-9041"

            val activeBeforePost = ctx.txRunner.inTransaction {
                ctx.regRepo.findActiveForStudent("act-acm-contest", "2024116952")
            }
            activeBeforePost shouldBe null

            // 5. Missing CSRF token on POST is rejected with 403 Forbidden
            val csrfMissing = client.submitForm(
                url = "/r/ACM-9041/confirm",
                formParameters = parameters {}
            )
            csrfMissing.status shouldBe HttpStatusCode.Forbidden

            // 6. Valid CSRF confirmation issues pass and enables RFC-5545 .ics export
            val csrf = extractCsrf(landingHtml)
            val confirmResp = client.submitForm(
                url = "/r/ACM-9041/confirm",
                formParameters = parameters { append("_csrf", csrf) }
            )
            confirmResp.status shouldBe HttpStatusCode.Found
            confirmResp.headers[HttpHeaders.Location] shouldBe "/passes"

            val activeAfterPost = ctx.txRunner.inTransaction {
                ctx.regRepo.findActiveForStudent("act-acm-contest", "2024116952")
            }
            activeAfterPost shouldNotBe null
            activeAfterPost!!.status shouldBe RegistrationStatus.REGISTERED

            val icsResp = client.get("/passes/${activeAfterPost.id}/calendar.ics")
            icsResp.status shouldBe HttpStatusCode.OK
            val icsText = icsResp.bodyAsText()
            icsText shouldContain "BEGIN:VCALENDAR"
            icsText shouldContain "BEGIN:VALARM"
        }
    }

    "Concurrency stress test (NF-02) & FIFO waitlist auto-promotion (REG-03 / MGMT-02): 200 coroutines vs 50 seats" {
        testApplication {
            lateinit var ctx: AppContext
            application { ctx = testModule() }
            startApplication()

            val stressActId = "act-stress-50"
            val hash = PasswordHasher.hash("swjtu123")

            ctx.txRunner.inTransaction {
                ctx.activityRepo.insert(
                    Activity(
                        id = stressActId,
                        shortCode = "STR-0050",
                        clubId = "club-acm",
                        titleEn = "Concurrency Stress Contest",
                        titleZh = "高并发抢票压测专场",
                        category = ActivityCategory.TECH,
                        vibe = VibeTheme.COBALT,
                        zoneId = "x3",
                        coverPath = "/assets/covers/cover_acm.jpg",
                        locationEn = "Bldg 3 X30412",
                        locationZh = "三号教学楼 X30412",
                        prevLocationEn = null,
                        prevLocationZh = null,
                        startTime = Instant.parse("2026-12-20T11:00:00Z"),
                        endTime = Instant.parse("2026-12-20T13:00:00Z"),
                        registrationDeadline = Instant.parse("2026-12-20T08:00:00Z"),
                        capacity = 50,
                        storedState = StoredActivityState.PUBLISHED,
                        eligibility = EligibilityRule(),
                        requirementTextEn = "Open",
                        requirementTextZh = "全校开放",
                        introEn = "Stress test",
                        introZh = "并发压测",
                        returnReason = null,
                        cancelReason = null,
                        createdBy = "ACM-001",
                        createdAt = Instant.parse("2026-12-06T00:00:00Z")
                    )
                )
                for (i in 1..200) {
                    val uid = "202588${String.format("%04d", i)}"
                    ctx.userRepo.insert(
                        UserAccount(
                            userId = uid,
                            passwordHash = hash,
                            nameEn = "Peer $i",
                            nameZh = "并发同学 $i",
                            initials = "P",
                            yearOfStudy = 1,
                            campus = "Xipu",
                            collegeEn = "SWJTU-Leeds",
                            collegeZh = "利兹学院"
                        )
                    )
                }
            }

            // Fire 200 parallel coroutines across Dispatchers.Default competing for 50 seats
            val outcomes = withContext(Dispatchers.Default) {
                (1..200).map { i ->
                    val uid = "202588${String.format("%04d", i)}"
                    async { ctx.registrationService.register(stressActId, uid) }
                }.awaitAll()
            }

            outcomes.count { it is RegistrationOutcome.Confirmed } shouldBe 50
            outcomes.count { it is RegistrationOutcome.Waitlisted } shouldBe 150

            val (confirmedCount, waitlistBefore) = ctx.txRunner.inTransaction {
                ctx.regRepo.countConfirmed(stressActId) to ctx.regRepo.findWaitlistOrdered(stressActId)
            }
            confirmedCount shouldBe 50
            waitlistBefore shouldHaveSize 150

            val firstTwoWaitlisted = waitlistBefore.take(2).map { it.studentId }

            // Officer (ACM-001) expands capacity by +2 -> exact first 2 FIFO waitlisted students auto-promote
            val officerAuth = ctx.txRunner.inTransaction { ctx.userRepo.resolveRoleContext("ACM-001")!! }
            val promoRes = ctx.activityService.increaseCapacity(officerAuth, stressActId, delta = 2)
            promoRes shouldBe MutationOutcome.Success(promotedCount = 2)

            ctx.txRunner.inTransaction {
                ctx.regRepo.countConfirmed(stressActId) shouldBe 52
                ctx.regRepo.findWaitlistOrdered(stressActId) shouldHaveSize 148
                for (promotedStudent in firstTwoWaitlisted) {
                    val reg = ctx.regRepo.findActiveForStudent(stressActId, promotedStudent)
                    reg shouldNotBe null
                    reg!!.status shouldBe RegistrationStatus.REGISTERED
                    val notis = ctx.notiRepo.findByRecipient(promotedStudent)
                    notis.any { it.type == "WAITLIST_PROMOTED" } shouldBe true
                }
            }
        }
    }

    "RBAC boundaries, Teacher Review approval workflow, 108 SWJTU societies, and zero-CDN / zero-emoji UI hygiene" {
        testApplication {
            application { testModule() }

            val studentClient = createClient {
                followRedirects = false
                install(HttpCookies)
            }
            studentClient.submitForm(
                url = "/login",
                formParameters = parameters {
                    append("userId", "2024116952")
                    append("password", "swjtu123")
                    append("returnTo", "/")
                }
            )

            // Student cannot access /manage or /review
            studentClient.get("/manage").status shouldBe HttpStatusCode.Forbidden
            studentClient.get("/review").status shouldBe HttpStatusCode.Forbidden

            val homeResp = studentClient.get("/")
            homeResp.status shouldBe HttpStatusCode.OK
            val homeHtml = homeResp.bodyAsText()
            val studentCsrf = extractCsrf(homeHtml)

            // Student POST to teacher approval endpoint is rejected with 403
            val unauthApprove = studentClient.submitForm(
                url = "/review/act-pending-math/approve",
                formParameters = parameters { append("_csrf", studentCsrf) }
            )
            unauthApprove.status shouldBe HttpStatusCode.Forbidden

            // Directory displays all 108 seeded SWJTU clubs (Spec S01 100+ scale)
            val clubsHtml = studentClient.get("/clubs").bodyAsText()
            val clubsDoc = Jsoup.parse(clubsHtml)
            clubsDoc.select(".club-card").size shouldBeGreaterThanOrEqual 108
            clubsDoc.select(".club-card [data-club-avatar]").size shouldBe clubsDoc.select(".club-card").size
            clubsDoc.select(".club-card > p").eachText().none { it.lastOrNull() in listOf('.', '。', '．') } shouldBe true
            val conflict = Jsoup.parse(homeHtml).select("[data-activity-card]")
                .first { it.selectFirst("[data-activity-link]")?.attr("href") == "/activities/act-acm-contest" }
            conflict.selectFirst(".micro-tag.overlap")!!.text() shouldBe "时间冲突"

            // Zero external CDN links and zero unicode emojis in rendered pages (Spec S15 & Design System)
            for (html in listOf(homeHtml, clubsHtml, studentClient.get("/passes").bodyAsText())) {
                val doc = Jsoup.parse(html)
                doc.select("script[src], link[href], img[src]").forEach { el ->
                    val ref = el.attr("src").ifEmpty { el.attr("href") }
                    ref shouldNotContain "http://"
                    ref shouldNotContain "https://"
                }
                val hasEmoji = html.codePoints().anyMatch { cp ->
                    cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF
                }
                hasEmoji shouldBe false
            }

            // Assigned Teacher (T-00891) approves pending Math Modeling activity (MCM-5520)
            val teacherClient = createClient {
                followRedirects = false
                install(HttpCookies)
            }
            teacherClient.submitForm(
                url = "/login",
                formParameters = parameters {
                    append("userId", "T-00891")
                    append("password", "swjtu123")
                    append("returnTo", "/review")
                }
            )
            val reviewHtml = teacherClient.get("/review").bodyAsText()
            reviewHtml shouldContain "新秀杯"
            val pendingNotices = Jsoup.parse(teacherClient.get("/notifications").bodyAsText())
            pendingNotices.select("[data-notification-unread=true] form[data-notification-target=/review?selected=act-pending-math]").shouldHaveSize(1)
            Jsoup.parse(reviewHtml).selectFirst(".listing-toolbar a[aria-current=page]")!!.text() shouldBe "待审核活动"
            val reviewedBefore = Jsoup.parse(teacherClient.get("/review?status=reviewed").bodyAsText())
            reviewedBefore.selectFirst(".listing-toolbar a[aria-current=page]")!!.text() shouldBe "已审核活动"
            reviewedBefore.select("a[href=/activities/act-pending-math]").shouldHaveSize(0)
            val teacherCsrf = extractCsrf(reviewHtml)
            studentClient.submitForm("/notifications/noti-2/open", parameters {
                append("_csrf", studentCsrf)
            }).status shouldBe HttpStatusCode.NotFound
            val openedNotice = teacherClient.submitForm("/notifications/noti-2/open", parameters {
                append("_csrf", teacherCsrf)
            })
            openedNotice.status shouldBe HttpStatusCode.Found
            openedNotice.headers[HttpHeaders.Location] shouldBe "/review?selected=act-pending-math"
            Jsoup.parse(teacherClient.get("/notifications").bodyAsText())
                .select("[data-notification-unread=false] form[action=/notifications/noti-2/open]").shouldHaveSize(1)
            Jsoup.parse(studentClient.get("/notifications").bodyAsText())
                .select("[data-notification-unread=true] form[action=/notifications/noti-1/open]").shouldHaveSize(1)
            val teacherHome = Jsoup.parse(teacherClient.get("/").bodyAsText())
            teacherHome.select(".nav-links a[href=/review]").shouldHaveSize(1)
            teacherHome.select(".nav-links a[href=/clubs]").shouldHaveSize(1)
            teacherHome.select("nav a[href=/passes]").shouldHaveSize(0)
            teacherClient.get("/passes").status shouldBe HttpStatusCode.Forbidden
            val teacherClubPath = "/clubs/club-acm/membership"
            val teacherClub = Jsoup.parse(teacherClient.get(teacherClubPath).bodyAsText())
            teacherClub.select(".club-profile-title-row button[value=follow]").shouldHaveSize(1)
            teacherClub.select("#club-application-title, #pitch, button[value=apply]").shouldHaveSize(0)
            teacherClient.submitForm(teacherClubPath, parameters {
                append("_csrf", teacherCsrf)
                append("action", "apply")
                append("pitch", "This account should not be allowed to apply.")
            }).status shouldBe HttpStatusCode.Forbidden
            val teacherDetail = Jsoup.parse(teacherClient.get("/activities/act-acm-contest").bodyAsText())
            teacherDetail.select("form[data-activity-registration]").shouldHaveSize(0)
            teacherDetail.selectFirst("form[action=/review/act-acm-contest/remove] .review-remove-status")!!.text() shouldBe "已审核"
            teacherHome.select("[data-activity-link][href=/activities/act-pending-math]").shouldHaveSize(0)
            teacherClient.get("/activities/act-pending-math").status shouldBe HttpStatusCode.NotFound
            teacherClient.get("/activities/act-pending-math/poster").status shouldBe HttpStatusCode.NotFound
            teacherClient.get("/qr/MCM-5520.svg").status shouldBe HttpStatusCode.NotFound
            val studentDetail = Jsoup.parse(studentClient.get("/activities/act-acm-contest").bodyAsText())
            studentDetail.select("form[data-activity-registration] button:not([disabled])").shouldHaveSize(1)
            studentDetail.select(".sheet-review-status").shouldHaveSize(0)
            teacherClient.submitForm("/r/ACM-9041/confirm", parameters {
                append("_csrf", teacherCsrf)
            }).status shouldBe HttpStatusCode.Forbidden

            val approveResp = teacherClient.submitForm(
                url = "/review/act-pending-math/approve",
                formParameters = parameters { append("_csrf", teacherCsrf) }
            )
            approveResp.status shouldBe HttpStatusCode.Found
            val reviewedAfter = Jsoup.parse(teacherClient.get("/review?status=reviewed").bodyAsText())
            reviewedAfter.select(".reviewed-activities-grid .luma-card a[data-activity-link][href=/activities/act-pending-math]").shouldHaveSize(1)
            reviewedAfter.select(".flash-toast").shouldHaveSize(0)
            reviewedAfter.select(".submission-error").shouldHaveSize(0)

            teacherClient.submitForm("/review/act-pending-math/approve", parameters {
                append("_csrf", teacherCsrf)
            }).status shouldBe HttpStatusCode.Found
            val rejectedReview = Jsoup.parse(teacherClient.get("/review").bodyAsText())
            rejectedReview.selectFirst(".submission-error")!!.text() shouldBe "该活动已被处理"
            rejectedReview.select(".flash-toast").shouldHaveSize(0)

            // Now student sees approved activity in discover stream and vector QR SVG resolves
            studentClient.get("/").bodyAsText() shouldContain "新秀杯"
            val discovery = Jsoup.parse(studentClient.get("/?q=ACM&open=1").bodyAsText())
            discovery.select(".listing-toolbar a").any {
                val href = it.attr("href")
                href.contains("cat=LITERATURE") && href.contains("q=ACM") && href.contains("open=1")
            } shouldBe true
            val qrResp = studentClient.get("/qr/MCM-5520.svg")
            qrResp.status shouldBe HttpStatusCode.OK
            qrResp.bodyAsText() shouldContain "<svg"

            reviewedAfter.selectFirst("#reviewed-act-pending-math .luma-review-status")!!.text() shouldBe "已审核"
            reviewedAfter.select("form[action=/review/act-pending-math/remove]").shouldHaveSize(0)
            reviewedAfter.select("form[action$=/takedown]").shouldHaveSize(0)
            val oldNotices = Jsoup.parse(teacherClient.get("/notifications").bodyAsText())
            oldNotices.select("form[data-notification-target=/review?status=reviewed#reviewed-act-pending-math]").shouldHaveSize(1)
            studentClient.submitForm("/review/act-pending-math/remove", parameters {
                append("_csrf", studentCsrf)
            }).status shouldBe HttpStatusCode.Forbidden
            val removed = teacherClient.submitForm("/review/act-pending-math/remove", parameters {
                append("_csrf", teacherCsrf)
            })
            removed.status shouldBe HttpStatusCode.Found
            removed.headers[HttpHeaders.Location] shouldBe "/review?status=reviewed"
            teacherClient.get("/review?status=reviewed").bodyAsText() shouldNotContain "act-pending-math"
            studentClient.get("/").bodyAsText() shouldNotContain "act-pending-math"
            studentClient.get("/activities/act-pending-math").status shouldBe HttpStatusCode.NotFound
        }
    }

    "Organizer Studio (/manage), Poster (/poster), Notifications, Locale toggle, and UTF-8 BOM CSV export render cleanly" {
        testApplication {
            lateinit var ctx: AppContext
            application { ctx = testModule() }

            val officerClient = createClient {
                followRedirects = false
                install(HttpCookies)
            }
            officerClient.submitForm(
                url = "/login",
                formParameters = parameters {
                    append("userId", "ACM-001")
                    append("password", "swjtu123")
                    append("returnTo", "/manage")
                }
            )

            val officerHome = Jsoup.parse(officerClient.get("/").bodyAsText())
            officerHome.selectFirst("#discover-title")!!.text() shouldBe "社团活动"
            officerHome.select(".luma-side-rail .rail-panel").shouldHaveSize(0)
            officerHome.selectFirst(".account-name")!!.text() shouldBe "ACM 协会"
            officerHome.selectFirst(".account-id")!!.text() shouldBe "社团编号 ACM-001"
            officerHome.select(".account-menu .account-action").shouldHaveSize(1)
            officerHome.select("[data-activity-link]").eachAttr("href") shouldBe listOf("/activities/act-acm-contest")
            val officerActivity = Jsoup.parse(officerClient.get("/activities/act-acm-contest").bodyAsText())
            officerActivity.selectFirst("a[href=/manage?selected=act-acm-contest]")!!.text() shouldBe "管理"
            officerActivity.select("form[data-activity-registration]").shouldHaveSize(0)
            officerActivity.select("form[action$=/theme]").shouldHaveSize(0)
            val officerManageHtml = officerClient.get("/manage").bodyAsText()
            val officerManage = Jsoup.parse(officerManageHtml)
            officerManage.select("#activity-act-acm-contest").shouldHaveSize(1)
            officerManage.selectFirst(".listing-intro h1")!!.text() shouldBe "活动管理"
            val activityCard = officerManage.selectFirst("#activity-act-acm-contest")!!
            activityCard.select(".manage-activity-summary > *").shouldHaveSize(3)
            activityCard.select("img.manage-activity-cover").shouldHaveSize(1)
            activityCard.select("form").shouldHaveSize(0)
            val selectedManagement = Jsoup.parse(officerClient.get("/manage?selected=act-acm-contest").bodyAsText())
            val publishedEditForm = selectedManagement.selectFirst("dialog#manage-act-acm-contest[open] form[action$=/edit]")!!
            publishedEditForm.select("button[name=action]").eachAttr("value") shouldBe listOf("submit")
            officerManage.selectFirst(".poster-form-heading #m-club")!!.text() shouldBe "ACM 协会"
            officerManage.select(".poster-publish-form [name=clubId], .poster-publish-form [name=vibe]").shouldHaveSize(0)
            val officerPublishForm = officerManage.selectFirst("form[action=/manage/activities]")!!
            officerPublishForm.selectFirst("#m-title")!!.attr("placeholder") shouldBe "请输入活动名称"
            officerPublishForm.selectFirst("#m-intro")!!.attr("placeholder") shouldBe "请输入活动简介"
            officerPublishForm.selectFirst("label[for=m-req]")!!.text() shouldBe "参与学院要求"
            officerPublishForm.selectFirst("#m-req")!!.attr("value") shouldBe "全校学生"
            officerPublishForm.select(".poster-date-placeholder").eachText() shouldBe listOf("YYYY/MM/DD --:--", "YYYY/MM/DD --:--")
            officerPublishForm.select("fieldset, button[value=draft]").shouldHaveSize(0)
            val publishCsrf = extractCsrf(officerManageHtml)
            officerClient.submitForm("/manage/activities", parameters {
                append("_csrf", publishCsrf)
                append("clubId", "club-math")
            }).status shouldBe HttpStatusCode.Forbidden
            officerClient.submitForm("/manage/activities", parameters {
                append("_csrf", publishCsrf)
                append("title", "ACM 固定社团发布测试")
                append("location", "图书馆")
                append("startTime", "2026-12-20T18:30")
                append("deadline", "2026-12-20T17:00")
                append("capacity", "24")
                append("requirements", "全校学生")
                append("intro", "测试活动")
            }).status shouldBe HttpStatusCode.Found
            ctx.txRunner.inTransaction {
                val activity = ctx.activityRepo.findByClubIds(setOf("club-acm")).single { it.titleZh == "ACM 固定社团发布测试" }
                activity.endTime shouldBe activity.startTime.plusSeconds(7200)
                activity.capacity shouldBe 24
            }
            val registrationsBeforeEdit = ctx.txRunner.inTransaction { ctx.regRepo.countConfirmed("act-acm-contest") }
            officerClient.submitForm("/manage/activities/act-acm-contest/edit", parameters {
                append("_csrf", publishCsrf)
                append("action", "submit")
                append("title", "新生程序设计竞赛 · 修订")
                append("location", "图书馆")
                append("start", "2026-12-20T18:30")
                append("deadline", "2026-12-20T17:00")
                append("capacity", "45")
                append("requirements", "全校学生")
                append("intro", "修订后的竞赛介绍")
            }).status shouldBe HttpStatusCode.Found
            ctx.txRunner.inTransaction {
                ctx.activityRepo.findById("act-acm-contest")!!.storedState shouldBe StoredActivityState.PENDING_REVIEW
                ctx.regRepo.countConfirmed("act-acm-contest") shouldBe registrationsBeforeEdit
            }

            val adminClient = createClient {
                followRedirects = false
                install(HttpCookies)
            }
            adminClient.submitForm("/login", parameters {
                append("userId", "A-DEMO")
                append("password", "swjtu123")
                append("role", "admin")
            }).status shouldBe HttpStatusCode.Found

            val adminActivities = Jsoup.parse(adminClient.get("/").bodyAsText())
            adminActivities.select("[data-activity-link][href=/activities/act-pending-math]").shouldHaveSize(0)
            adminActivities.select("[data-activity-link][href=/activities/act-acm-contest]").shouldHaveSize(0)
            adminActivities.select("[data-activity-link][href=/activities/act-guitar-night]").shouldHaveSize(1)
            adminActivities.select(".nav-links a[href=/review] .nav-badge").single().text() shouldBe "3"
            adminClient.get("/notifications").bodyAsText() shouldContain "暂无通知"

            val clubPath = "/clubs/club-acm/membership"
            val adminClubPage = adminClient.get(clubPath).bodyAsText()
            val adminClub = Jsoup.parse(adminClubPage)
            adminClub.select(".club-detail-sheet form").shouldHaveSize(1)
            adminClub.select(".club-detail-sheet button[value=follow]").shouldHaveSize(1)
            val clubCsrf = extractCsrf(adminClubPage)
            for (action in listOf("apply", "approve", "reject", "profile", "handover")) {
                adminClient.submitForm(clubPath, parameters {
                    append("_csrf", clubCsrf)
                    append("action", action)
                }).status shouldBe HttpStatusCode.Forbidden
            }
            adminClient.submitForm(clubPath, parameters {
                append("_csrf", clubCsrf)
                append("action", "follow")
            }).status shouldBe HttpStatusCode.Found
            Jsoup.parse(adminClient.get(clubPath).bodyAsText())
                .select(".club-detail-sheet button[value=unfollow]").shouldHaveSize(1)
            adminClient.submitForm(clubPath, parameters {
                append("_csrf", clubCsrf)
                append("action", "unfollow")
            }).status shouldBe HttpStatusCode.Found

            val manageResp = adminClient.get("/manage?roster=act-guitar-night")
            manageResp.status shouldBe HttpStatusCode.OK
            val manageHtml = manageResp.bodyAsText()
            manageHtml shouldContain "犀湖暮色不插电音乐会"
            manageHtml shouldContain "YYM-9A4C"
            val publishForm = Jsoup.parse(manageHtml).selectFirst("form[action=/manage/activities]")!!
            publishForm.select("input[type=datetime-local]").eachAttr("name") shouldBe
                listOf("startTime", "deadline")
            publishForm.select("select[name=category] option").eachAttr("value") shouldBe
                ActivityCategory.entries.map { it.name }

            val posterResp = officerClient.get("/activities/act-guitar-night/poster")
            posterResp.status shouldBe HttpStatusCode.OK
            posterResp.bodyAsText() shouldContain "/qr/YYM-1212.svg"

            val notiResp = officerClient.get("/notifications")
            notiResp.status shouldBe HttpStatusCode.OK

            officerClient.get("/manage/activities/act-guitar-night/roster.csv").status shouldBe HttpStatusCode.Forbidden
            val csvResp = adminClient.get("/manage/activities/act-guitar-night/roster.csv")
            csvResp.status shouldBe HttpStatusCode.OK
            val csvText = csvResp.bodyAsText()
            csvText shouldContain "\"RefCode\",\"StudentID\",\"Name\""
            csvText shouldContain "2024116952"

            // Switch language zh -> en and verify English copy renders
            officerClient.submitForm(
                url = "/locale",
                formParameters = parameters { append("returnTo", "/") }
            ).status shouldBe HttpStatusCode.Found
            officerClient.get("/").bodyAsText() shouldContain "Societies"

            // 404 custom error page and standalone Mobile PWA manifest render cleanly
            officerClient.get("/activities/non-existent-id").status shouldBe HttpStatusCode.NotFound
            val manifestResp = officerClient.get("/manifest.webmanifest")
            manifestResp.status shouldBe HttpStatusCode.OK
            manifestResp.bodyAsText() shouldContain "\"standalone\""
            officerClient.get("/sw.js").status shouldBe HttpStatusCode.OK
        }
    }

    "Club participation, role handover and audited emergency takedown use normal Web routes" {
        testApplication {
            lateinit var ctx: AppContext
            application { ctx = testModule() }
            suspend fun signIn(user: String) = createClient {
                followRedirects = false
                install(HttpCookies)
            }.also { client ->
                client.submitForm("/login", parameters {
                    append("userId", user)
                    append("password", "swjtu123")
                    if (user == "A-DEMO") append("role", "admin")
                }).status shouldBe HttpStatusCode.Found
            }

            val student = signIn("2024116952")
            val officer = signIn("ACM-001")
            val teacher = signIn("T-00891")
            val club = "/clubs/club-acm/membership"
            val studentPage = student.get(club)
            studentPage.status shouldBe HttpStatusCode.OK
            val studentHtml = studentPage.bodyAsText()
            val studentDoc = Jsoup.parse(studentHtml)
            studentDoc.select(".club-profile-title-row button[value=follow]").shouldHaveSize(1)
            studentDoc.selectFirst("#club-application-title")!!.text() shouldBe "申请加入 — 填写个人简介"
            val studentCsrf = extractCsrf(studentHtml)
            val officerCsrf = extractCsrf(officer.get(club).bodyAsText())
            val teacherCsrf = extractCsrf(teacher.get("/review").bodyAsText())

            officer.submitForm(club, parameters {
                append("_csrf", officerCsrf)
                append("action", "profile")
                append("descriptionZh", "新版社团介绍。欢迎加入。")
                append("descriptionEn", "Updated club profile. All are welcome.")
                append("emblemPath", "/assets/icons/swjtu-brand.svg")
            }).status shouldBe HttpStatusCode.Found
            Jsoup.parse(student.get(club).bodyAsText())
                .selectFirst(".club-profile-description")!!.text() shouldBe "新版社团介绍。欢迎加入"
            val clubCard = Jsoup.parse(student.get("/clubs").bodyAsText()).select(".club-card")
                .first { it.selectFirst("a[data-club-link]")?.attr("href") == club }
            clubCard.selectFirst("img[data-club-avatar]")!!.attr("src") shouldBe "/assets/icons/swjtu-brand.svg"
            clubCard.selectFirst("p")!!.text() shouldBe "新版社团介绍。欢迎加入"
            val acmCard = Jsoup.parse(student.get("/").bodyAsText()).select("[data-activity-card]")
                .first { it.selectFirst("[data-activity-link]")?.attr("href") == "/activities/act-acm-contest" }
            acmCard.selectFirst("img[data-club-avatar]")!!.attr("src") shouldBe "/assets/icons/swjtu-brand.svg"
            val passCards = Jsoup.parse(student.get("/passes").bodyAsText()).select(".ticket-card")
            passCards.isNotEmpty() shouldBe true
            passCards.all { it.selectFirst("[data-club-avatar]") != null } shouldBe true

            val officerClubs = Jsoup.parse(officer.get("/clubs").bodyAsText())
            officerClubs.select(".clubs-grid").shouldHaveSize(0)
            officerClubs.selectFirst("h1#club-announcements-title")!!.text() shouldBe "社团公告"
            val postNews = officerClubs.selectFirst("form[action=/clubs/news]")!!
            postNews.selectFirst("#news-club")!!.text() shouldBe "ACM 协会"
            postNews.select("[name=clubId]").shouldHaveSize(0)
            postNews.nextElementSibling()!!.text() shouldBe "已发布的社团公告"
            officer.submitForm("/clubs/news", parameters {
                append("_csrf", officerCsrf)
                append("clubId", "club-math")
                append("title", "Wrong club")
                append("body", "Unauthorised announcement")
            }).status shouldBe HttpStatusCode.Forbidden
            repeat(2) { attempt ->
                officer.submitForm("/clubs/news", parameters {
                    append("_csrf", officerCsrf)
                    append("title", "Recruitment notice $attempt")
                    append("body", "Sign up for the published event.")
                    append("activityCode", "ACM-9041")
                }).status shouldBe HttpStatusCode.Found
            }
            ctx.txRunner.inTransaction {
                val posted = ctx.newsRepo.findRecent("club-acm").filter { it.titleEn.startsWith("Recruitment notice") }
                posted.map { it.linkedActivityId } shouldBe listOf("act-acm-contest")
            }
            val notice = ctx.txRunner.inTransaction {
                ctx.newsRepo.findRecent("club-acm").first { it.titleEn == "Recruitment notice 0" }
            }
            val deletePath = "/clubs/news/${notice.id}/delete"
            val officerAnnouncements = Jsoup.parse(officer.get("/clubs").bodyAsText())
            officerAnnouncements.select("form[action=$deletePath] button").shouldHaveSize(1)
            val studentAnnouncements = Jsoup.parse(student.get("/clubs").bodyAsText())
            studentAnnouncements.select(".clubs-grid h2#club-announcements-title").shouldHaveSize(1)
            studentAnnouncements.select("form[action=$deletePath]").shouldHaveSize(0)
            student.submitForm(deletePath, parameters { append("_csrf", studentCsrf) }).status shouldBe HttpStatusCode.Forbidden
            officer.submitForm(deletePath, parameters { append("_csrf", officerCsrf) }).status shouldBe HttpStatusCode.Found
            student.get("/clubs").bodyAsText() shouldNotContain "Recruitment notice 0"
            student.submitForm(club, parameters {
                append("_csrf", studentCsrf)
                append("action", "follow")
            }).status shouldBe HttpStatusCode.Found
            student.submitForm(club, parameters {
                append("_csrf", studentCsrf)
                append("action", "apply")
                append("pitch", "I would like to practise competitive programming.")
            }).status shouldBe HttpStatusCode.Found
            val updatedClub = Jsoup.parse(student.get(club).bodyAsText())
            updatedClub.selectFirst(".club-following-label")!!.text() shouldBe "已关注"
            updatedClub.selectFirst(".club-application-submitted[disabled]")!!.text() shouldBe "已提交"
            updatedClub.select(".flash-toast").shouldHaveSize(0)
            officer.get(club).bodyAsText() shouldContain "competitive programming"
            officer.submitForm(club, parameters {
                append("_csrf", officerCsrf)
                append("action", "approve")
                append("studentId", "2024116952")
            }).status shouldBe HttpStatusCode.Found
            ctx.txRunner.inTransaction {
                ctx.clubParticipation.followedClubs("2024116952") shouldBe setOf("club-acm")
                ctx.userRepo.resolveRoleContext("2024116952")!!.memberClubIds.contains("club-acm") shouldBe true
            }

            teacher.submitForm("/review/act-pending-math/return", parameters {
                append("_csrf", teacherCsrf)
                append("reason", "Please update the venue and schedule")
            }).status shouldBe HttpStatusCode.Found
            val admin = signIn("A-DEMO")
            val editPage = admin.get("/manage?selected=act-pending-math").bodyAsText()
            val editDoc = Jsoup.parse(editPage)
            editDoc.selectFirst("dialog[open] .management-review-advice strong")!!.text() shouldBe "修改建议"
            Jsoup.parse(admin.get("/").bodyAsText()).select("[data-activity-link][href=/activities/act-pending-math]").shouldHaveSize(0)
            student.get("/").bodyAsText() shouldNotContain "act-pending-math"
            val editForm = editDoc.selectFirst("dialog[open] .management-edit-form")!!
            editForm.select("button[name=action]").eachAttr("value") shouldBe listOf("submit")
            editForm.select("input[type=datetime-local]").eachAttr("name") shouldBe listOf("start", "deadline")
            val adminCsrf = extractCsrf(editPage)
            val originalDuration = ctx.txRunner.inTransaction {
                val activity = ctx.activityRepo.findById("act-pending-math")!!
                java.time.Duration.between(activity.startTime, activity.endTime)
            }
            admin.submitForm("/manage/activities/act-pending-math/edit", parameters {
                append("_csrf", adminCsrf)
                append("action", "submit")
                append("title", "建模挑战")
                append("location", "Xipu Library")
                append("requirements", "All students")
                append("intro", "An introduction to modelling")
                append("start", "2026-12-20T10:00")
                append("deadline", "2026-12-19T18:00")
                append("capacity", "30")
            }).status shouldBe HttpStatusCode.Found
            teacher.get("/notifications").bodyAsText() shouldContain "/review?selected=act-pending-math"
            ctx.txRunner.inTransaction {
                val updated = ctx.activityRepo.findById("act-pending-math")!!
                updated.locationZh shouldBe "Xipu Library"
                updated.endTime shouldBe updated.startTime.plus(originalDuration)
                updated.storedState shouldBe StoredActivityState.PENDING_REVIEW
            }

            val rescheduled = officer.submitForm("/manage/activities/act-acm-contest/reschedule", parameters {
                append("_csrf", officerCsrf)
                append("start", "2026-12-20T10:00")
                append("end", "2026-12-20T12:00")
            })
            rescheduled.status shouldBe HttpStatusCode.Found
            rescheduled.headers[HttpHeaders.Location] shouldBe "/manage?selected=act-acm-contest"
            ctx.txRunner.inTransaction {
                ctx.activityRepo.findById("act-acm-contest")!!.startTime shouldBe Instant.parse("2026-12-20T02:00:00Z")
            }

            officer.submitForm(club, parameters {
                append("_csrf", officerCsrf)
                append("action", "handover")
                append("role", "OFFICER")
                append("from", "ACM-001")
                append("studentId", "2024116952")
            }).status shouldBe HttpStatusCode.Found
            ctx.txRunner.inTransaction {
                ctx.userRepo.resolveRoleContext("2024116952")!!.canManageClub("club-acm") shouldBe true
                ctx.userRepo.resolveRoleContext("ACM-001")!!.canManageClub("club-acm") shouldBe false
            }
            teacher.submitForm("/review/act-acm-contest/takedown", parameters {
                append("_csrf", teacherCsrf)
                append("reason", "Campus emergency")
            }).status shouldBe HttpStatusCode.Found
            ctx.txRunner.inTransaction {
                ctx.activityRepo.findById("act-acm-contest")!!.storedState shouldBe StoredActivityState.CANCELLED
                ctx.auditRepo.findRecent().map { it.action }.containsAll(
                    listOf("CLUB_ROLE_HANDOVER", "RESCHEDULE_ACTIVITY", "EMERGENCY_TAKEDOWN")
                ) shouldBe true
            }
        }
    }

    "An electronic pass can be checked in once during its event and is included in the CSV" {
        testApplication {
            lateinit var ctx: AppContext
            val now = Instant.parse("2026-12-12T11:00:00Z")
            application { ctx = testModule(clock = java.time.Clock.fixed(now, CAMPUS_ZONE)) }
            suspend fun signIn(user: String) = createClient {
                followRedirects = false
                install(HttpCookies)
            }.also { client ->
                client.submitForm("/login", parameters {
                    append("userId", user)
                    append("password", "swjtu123")
                    if (user == "A-DEMO") append("role", "admin")
                }).status shouldBe HttpStatusCode.Found
            }
            val reminderClock = java.time.Clock.fixed(now.minusSeconds(3600), CAMPUS_ZONE)
            fun dispatcher() = clubapp.domain.service.ReminderDispatcher(
                ctx.txRunner, ctx.regRepo, ctx.notiRepo, reminderClock
            )
            val student = signIn("2024116952")
            val officer = signIn("A-DEMO")
            dispatcher().dispatchDueReminders() shouldBeGreaterThanOrEqual 1
            dispatcher().dispatchDueReminders() shouldBe 0
            student.get("/passes/reg-lin-guitar/check-in.svg").bodyAsText() shouldContain "<svg"
            officer.get("/passes/reg-lin-guitar/check-in.svg").status shouldBe HttpStatusCode.NotFound
            val csrf = extractCsrf(officer.get("/manage?roster=act-guitar-night").bodyAsText())
            repeat(2) {
                officer.submitForm("/manage/activities/act-guitar-night/attendance", parameters {
                    append("_csrf", csrf)
                    append("refCode", "YYM-9A4C")
                }).status shouldBe HttpStatusCode.Found
            }
            ctx.txRunner.inTransaction {
                ctx.attendanceRepo.findForRegistrations(listOf("reg-lin-guitar")) shouldBe mapOf("reg-lin-guitar" to now)
            }
            val csv = officer.get("/manage/activities/act-guitar-night/roster.csv").bodyAsText()
            csv shouldContain "CheckedInAt"
            csv shouldContain now.toString()
            officer.submitForm("/manage/activities/act-guitar-night/attendance", parameters {
                append("_csrf", csrf)
                append("refCode", "YYM-9A4C")
                append("action", "undo")
            }).status shouldBe HttpStatusCode.Found
            ctx.txRunner.inTransaction {
                ctx.attendanceRepo.findForRegistrations(listOf("reg-lin-guitar")) shouldBe emptyMap()
            }
        }
    }

    "Login role selection checks accounts and preserves a pending QR redirect" {
        testApplication {
            application { testModule() }
            val client = createClient {
                followRedirects = false
                install(HttpCookies)
            }
            val page = Jsoup.parse(client.get("/login").bodyAsText())
            val artwork = client.get("/assets/login-campus-line-art.webp")
            artwork.status shouldBe HttpStatusCode.OK
            artwork.contentType()?.withoutParameters() shouldBe ContentType.parse("image/webp")
            page.select("select[name=role] option").eachAttr("value") shouldBe
                listOf("officer", "student", "teacher", "admin")
            page.selectFirst("input[name=password]")!!.hasAttr("value") shouldBe false

            suspend fun signIn(role: String, id: String, returnTo: String = "/") =
                client.submitForm("/login", parameters {
                    append("role", role)
                    append("userId", id)
                    append("password", "swjtu123")
                    append("returnTo", returnTo)
                })

            signIn("admin", "2024116952").headers[HttpHeaders.Location] shouldContain "/login?error=1"
            signIn("student", "2024116952", "/r/ACM-9041").headers[HttpHeaders.Location] shouldBe "/r/ACM-9041"
            Jsoup.parse(client.get("/").bodyAsText()).selectFirst(".account-name")!!.text() shouldBe "倪开渊"
            signIn("teacher", "T-00891").headers[HttpHeaders.Location] shouldBe "/review"
            Jsoup.parse(client.get("/review").bodyAsText()).selectFirst(".account-name")!!.text() shouldBe "高熙溯"
            signIn("officer", "ACM-001").headers[HttpHeaders.Location] shouldBe "/manage"
            Jsoup.parse(client.get("/manage").bodyAsText()).selectFirst(".account-name")!!.text() shouldBe "ACM 协会"
            client.get("/admin").status shouldBe HttpStatusCode.Forbidden
            signIn("admin", "A-DEMO").headers[HttpHeaders.Location] shouldBe "/admin"
            val dashboard = client.get("/admin")
            dashboard.status shouldBe HttpStatusCode.OK
            val dashboardHtml = dashboard.bodyAsText()
            dashboardHtml shouldContain "近期审计记录"
            Jsoup.parse(dashboardHtml).selectFirst(".account-name")!!.text() shouldBe "管理员"
            client.get("/manage").status shouldBe HttpStatusCode.OK
        }
    }

    "The demo administrator cannot sign in outside demo mode" {
        testApplication {
            application { testModule(devMode = false) }
            val client = createClient { followRedirects = false }
            client.get("/login").bodyAsText() shouldNotContain "A-DEMO"
            val response = client.submitForm("/login", parameters {
                append("role", "admin")
                append("userId", "A-DEMO")
                append("password", "swjtu123")
            })
            response.headers[HttpHeaders.Location] shouldContain "/login?error=1"
        }
    }

    "Dialog registration and waitlist actions update the activity detail without success banners" {
        testApplication {
            lateinit var ctx: AppContext
            application { ctx = testModule() }
            val client = createClient {
                followRedirects = false
                install(HttpCookies)
            }
            client.submitForm("/login", parameters {
                append("userId", "2024116952")
                append("password", "swjtu123")
            }).status shouldBe HttpStatusCode.Found

            val listing = Jsoup.parse(client.get("/").bodyAsText())
            listing.select("dialog.activity-dialog").shouldHaveSize(1)
            listing.selectFirst("[data-activity-link][href=/activities/act-acm-contest]") shouldNotBe null

            val path = "/activities/act-acm-contest"
            val directDetail = client.get(path).bodyAsText()
            Jsoup.parse(directDetail).select(".activity-detail-sheet .sheet-heading").shouldHaveSize(1)
            Jsoup.parse(client.get("/r/ACM-9041").bodyAsText())
                .select(".activity-detail-sheet form[action=/r/ACM-9041/confirm]").shouldHaveSize(1)
            val notifications = Jsoup.parse(client.get("/notifications").bodyAsText())
            notifications.select("dialog.activity-dialog").shouldHaveSize(1)
            notifications.select("form[data-notification-target^=/activities/]").isNotEmpty() shouldBe true
            Jsoup.parse(client.get("/passes").bodyAsText()).select("dialog.activity-dialog").shouldHaveSize(1)
            suspend fun registerFromDialog() {
                val response = client.submitForm("$path/register", parameters {
                    append("_csrf", extractCsrf(directDetail))
                    append("presentation", "activity-dialog")
                })
                response.status shouldBe HttpStatusCode.Found
                response.headers[HttpHeaders.Location] shouldBe path
            }

            suspend fun cancelFromDetail(label: String) {
                val detail = client.get(path).bodyAsText()
                val cancel = Jsoup.parse(detail).selectFirst("form[action^=/passes/][action$=/cancel]")!!
                cancel.selectFirst("button")!!.text() shouldBe label
                detail shouldNotContain "flash-toast"
                val response = client.submitForm(cancel.attr("action"), parameters {
                    append("_csrf", extractCsrf(detail))
                    append("returnToActivity", "1")
                })
                response.status shouldBe HttpStatusCode.Found
                response.headers[HttpHeaders.Location] shouldBe path
                val updated = client.get(path).bodyAsText()
                updated shouldContain "$path/register"
                updated shouldNotContain "flash-toast"
            }

            registerFromDialog()
            client.get(path).bodyAsText() shouldContain "已报名"
            cancelFromDetail("取消报名")

            ctx.txRunner.inTransaction {
                val act = ctx.activityRepo.findById("act-acm-contest")!!
                ctx.activityRepo.update(act.copy(capacity = ctx.regRepo.countConfirmed(act.id)))
            }
            registerFromDialog()
            client.get(path).bodyAsText() shouldContain "候补 #1"
            cancelFromDetail("取消候补")

            val registrations = client.get("/passes").bodyAsText()
            val cancellation = client.submitForm("/passes/reg-lin-guitar/cancel", parameters {
                append("_csrf", extractCsrf(registrations))
            })
            cancellation.headers[HttpHeaders.Location] shouldBe "/passes"
            val emptyPage = Jsoup.parse(client.get("/passes").bodyAsText())
            emptyPage.selectFirst("h1")!!.text() shouldBe "我的报名"
            emptyPage.selectFirst(".registration-empty")!!.text() shouldBe "暂未报名任何活动"
            emptyPage.select(".flash-toast").shouldHaveSize(0)
        }
    }
})
