package clubapp.domain.port

import clubapp.domain.model.*
import java.time.Instant

interface TransactionRunner {
    suspend fun <T> inTransaction(block: () -> T): T
}

interface IdentityProvider {
    fun authenticate(userId: String, rawPassword: String): UserAccount?
}

fun interface ContentTranslator {
    suspend fun translate(texts: List<String>, source: String, target: String): List<String>?

    companion object {
        val Disabled = ContentTranslator { _, _, _ -> null }
    }
}

interface UserRepository {
    fun findById(userId: String): UserAccount?
    fun findAll(): List<UserAccount>
    fun resolveRoleContext(userId: String): UserRoleContext?
    fun insert(user: UserAccount)
}

interface ClubRepository {
    fun findById(clubId: String): Club?
    fun findAllActive(): List<Club>
    fun assignedTeacherIds(clubId: String): List<String>
    fun search(query: String?, category: ActivityCategory?, recruitingOnly: Boolean): List<Club>
}

interface ActivityRepository {
    fun findById(id: String): Activity?
    fun findByShortCode(shortCode: String): Activity?
    fun findAllPublishedAndCancelled(): List<Activity>
    fun findByClubIds(clubIds: Set<String>): List<Activity>
    fun findPendingByClubIds(clubIds: Set<String>): List<Activity>
    fun insert(activity: Activity)
    fun update(activity: Activity)
}

interface RegistrationRepository {
    fun findActiveForStudent(activityId: String, studentId: String): Registration?
    fun findById(regId: String): Registration?
    fun findByStudent(studentId: String): List<Registration>
    fun findByActivity(activityId: String): List<Registration>
    fun countConfirmed(activityId: String): Int
    fun findWaitlistOrdered(activityId: String): List<Registration>
    fun insert(registration: Registration)
    fun update(registration: Registration)
    fun markUnreadChangeForActivity(activityId: String)
    fun cancelAllForActivity(activityId: String)
    fun findDueUndispatchedReminders(now: Instant): List<DueReminderRecord>
    fun markReminderDispatched(regId: String, offsetKey: String, sentAt: Instant)
}

data class DueReminderRecord(
    val regId: String,
    val studentId: String,
    val activity: Activity,
    val offsetKey: String
)

interface NewsRepository {
    fun findRecent(clubId: String? = null, limit: Int = 30): List<NewsPost>
    fun insert(post: NewsPost)
    fun delete(id: String, clubId: String): Boolean
}

interface NotificationRepository {
    fun findByRecipient(userId: String, limit: Int = 30): List<NotificationItem>
    fun findByIdForRecipient(id: String, userId: String): NotificationItem?
    fun countUnread(userId: String): Int
    fun insert(item: NotificationItem)
    fun markRead(id: String, userId: String)
    fun markAllRead(userId: String)
}

interface AuditRepository {
    fun append(entry: AuditEntry)
    fun findRecent(limit: Int = 50): List<AuditEntry>
}

interface AttendanceRepository {
    fun findForRegistrations(registrationIds: List<String>): Map<String, Instant>
    fun checkIn(registrationId: String, now: Instant): Boolean
    fun undoCheckIn(registrationId: String): Boolean
}

data class ClubApplication(val studentId: String, val pitch: String)

interface ClubParticipationRepository {
    fun followedClubs(userId: String): Set<String>
    fun setFollowing(clubId: String, userId: String, following: Boolean)
    fun apply(clubId: String, userId: String, pitch: String): Boolean
    fun hasPendingApplication(clubId: String, userId: String): Boolean
    fun pending(clubId: String): List<ClubApplication>
    fun decide(clubId: String, userId: String, approve: Boolean): Boolean
    fun emblemPaths(clubIds: List<String>): Map<String, String>
    fun updateProfile(clubId: String, descriptionZh: String, descriptionEn: String, emblemPath: String?)
    fun roleAssignments(clubId: String, role: String): List<String>
    fun handover(clubId: String, role: String, from: String, to: String): Boolean
}
