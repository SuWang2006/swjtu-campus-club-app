# SWJTU Campus Club Activities

`swjtu.club` is a bilingual (Chinese / English) website where campus clubs post announcements, organize events, and manage sign-ups. Posters submit activities for review; once an approver approves an activity, participants can find it on the activities page and register for it. The site is built with Kotlin, Ktor 3, Exposed, and H2, and it can also be installed on a phone as a Progressive Web App.

## Run the website locally

Install JDK 21, then run this command from the project folder.

```sh
./start-local.sh
```

Open [http://localhost:8080](http://localhost:8080). The first run downloads dependencies and builds the app, so it takes a few minutes; later starts are much faster. The website keeps running after you close the terminal.

To stop the website, run this command from the project folder.

```sh
./stop-local.sh
```

If port 8080 is already in use, run `./start-local.sh 8090` and open [http://localhost:8090](http://localhost:8090). The startup log is written to `run-logs/server.log`. For development, you can run `./run` in the terminal and press Ctrl+C to stop.

## Demo accounts

Choose the role you need on the sign-in page. All four demo accounts use the password `swjtu123`.

| Role | Name | Account ID |
| --- | --- | --- |
| Participant | Ni Kaiyuan | `2024116952` |
| Approver | Gao Xisu | `T-00891` |
| Poster | ACM Association | `ACM-001` |
| Administrator | Administrator | `A-DEMO` |

## Roles and permissions

- **Participants** can browse activities and the campus map, register for an activity or join its waitlist, cancel a registration, view their electronic passes, and export events to a calendar. They can also follow clubs and apply to clubs that are recruiting.
- **Approvers** can see activities waiting for review and activities already reviewed, then approve a submission or return it with feedback. New review requests also appear in Notifications. Approvers can follow and unfollow clubs as well.
- **Posters** see their own club's public activities on the activities page. In Activity Management they can create activities, edit them, and submit them for review. Announcements are posted under the club linked to the account. Editing a published activity sends it back for review and keeps the existing registrations.
- **Administrators** can browse public activities. The Admin Overview shows club and activity counts plus recent audit records. On a club's detail page an administrator can follow or unfollow the club.

Click the arrow on a notification to mark it as read and open the related page. On desktop, activity details, club details, and activity management open in dialogs.

## Data storage

The website reads its current data from `data/campus_club.mv.db`. At startup it exports activity and registration CSV files to `data/csv_snapshots/`. Activities, announcements, and registrations are kept when you restart the site.

The EN / CN switch uses built-in interface translations. Approved activities are published with the text that was saved. Announcement translation is off by default; to enable it, set `LIBRETRANSLATE_URL` to your LibreTranslate server.

## Tests

```sh
./kotlin test
```

The tests cover sign-in and permissions, approver review, activity publishing, club announcements, notification read status, registration, and waitlists. One test simulates 200 participants registering for 50 places at the same time. GitHub Actions runs the same command.

## Project folders

| Folder | Contents |
| --- | --- |
| [domain](domain/) | Activity states, registration and waitlist rules, and repository interfaces |
| [database](database/) | H2 database, demo data, and CSV exports |
| [server](server/) | Kotlin server, Pebble templates, and static assets |
| [docs](docs/) | Project backlog, architecture, team plan, and demos |

## Build and deploy

```sh
./kotlin package -m server -f executable-jar
java --enable-native-access=ALL-UNNAMED -jar build/tasks/_server_executableJarJvm/server-jvm-executable.jar
```

The [Dockerfile](Dockerfile) builds the JAR and starts it with Java. The repository also includes a [Render configuration file](render.yaml).

| Environment variable | What it does |
| --- | --- |
| `PORT` | Website port. Defaults to `8080`. |
| `DEV_MODE` | Demo mode is on by default. Set it to `false` to disable the demo administrator account and the demo account switch and data reset endpoints. |
| `PUBLIC_BASE_URL` | Website address used in poster QR codes. |
| `SESSION_SECRET` | Session signing key. Use 64 hexadecimal characters. |
| `LIBRETRANSLATE_URL` | Optional translation server for club announcements. |

## Project materials

- [Product backlog](docs/Project-Backlog-Campus-Club-App-v2.xlsx)
- [Architecture and design decisions](docs/wiki/Architecture-and-ADRs.md)
- [Team plan](docs/wiki/Team-4-Member-Slices.md)
- [Image and font credits](CREDITS.md)
- Earlier [desktop demo](docs/swjtu-club-demo.mp4), [mobile demo](docs/swjtu-club-mobile.mp4), and [side-by-side demo](docs/swjtu-club-dual-demo.mp4)
