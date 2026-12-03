# ScholarSchool (MobileScholarSchool)

An **offline-first Android app for a school**, written in **Java**. Students manage fees, the library, hostel accommodation and their profile from one app. Administrators manage the same data from a five-tab admin console inside the same app. The backend is **Firebase** (Authentication + Cloud Firestore), and fee payments use **M-PESA (Safaricom Daraja) STK Push** in sandbox mode.

> **Status:** working prototype / coursework-grade project. Several parts (notably payments) are explicitly _sandbox only_. See [Section 14](#14-limitations-improvements-and-roadmap).

---

## Table of Contents

1. [Project Overview](#1-project-overview)
2. [Technology Stack](#2-technology-stack)
3. [Architecture](#3-architecture)
4. [Directory Structure](#4-directory-structure)
5. [Features and Implementation Status](#5-features-and-implementation-status)
6. [Installation and Setup](#6-installation-and-setup)
7. [Configuration](#7-configuration)
8. [Database Design](#8-database-design)
9. [Application Workflows](#9-application-workflows)
10. [APIs and Integrations](#10-apis-and-integrations)
11. [Security](#11-security)
12. [Testing and Troubleshooting](#12-testing-and-troubleshooting)
13. [Build and Deployment](#13-build-and-deployment)
14. [Limitations, Improvements and Roadmap](#14-limitations-improvements-and-roadmap)
15. [Contributing](#15-contributing)
16. [License and Acknowledgements](#16-license-and-acknowledgements)

---

## 1. Project Overview

| Item                            | Value                                       |
| ------------------------------- | ------------------------------------------- |
| App name                        | ScholarSchool (`app_name` in `strings.xml`) |
| Gradle root project             | `MobileScholarSchool`                       |
| Package / namespace             | `com.example.mobilescholarschool`           |
| Language                        | Java (source/target compatibility 11)       |
| minSdk / targetSdk / compileSdk | 24 / 37 / 37                                |
| Version                         | 1.0 (versionCode 1)                         |

### Problem

A school's student services (fees, library, hostels, registration) are often scattered across paper forms and separate systems, and students in areas with poor connectivity cannot rely on a purely online app.

### Objectives

- Give students one place to pay fees, borrow books, book hostels and view their registration status.
- Give staff one console to approve requests, allocate rooms, issue books, bill fees and verify payments.
- Keep working **without internet**: sign in, view cached data, and queue requests that sync later.

### Target users

- **Students**: the default role (Home, Library, Hostel, Payments, Profile tabs).
- **Administrators**: created through an invite-code sign-up (Library, Hostel, Payments, Courses, System tabs).

### Key features (summary)

- Email/password sign-up and sign-in, with **offline sign-in** and **offline sign-up**.
- Library: catalogue search, book requests, borrowed books, overdue tracking, fines.
- Hostel: six ways to search rooms, booking requests, admin approval and room allocation.
- Payments: M-PESA STK push (sandbox), patient polling, transaction history, notifications, printable registration details.
- Admin console with students, departments, library, hostels, fees, payment verification, reports and printing.
- Spring-animated floating pill navigation and swipe between tabs.

---

## 2. Technology Stack

| Area            | Technology                                                                                                               | Why it is used                                                                               |
| --------------- | ------------------------------------------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------- |
| Language        | Java 11                                                                                                                  | Main language of the project (no Kotlin source is present).                                  |
| UI              | Android Views, ConstraintLayout, Material 3 (`material 1.14.0`), RecyclerView, ViewPager2                                | Layouts in XML, many screens built in code (`ListScreenFragment`, `FormBuilder`, `AdminUi`). |
| Animation       | `androidx.dynamicanimation 1.1.0`, AndroidX Transitions                                                                  | Spring physics for swipe navigation; spring interpolator for the pill.                       |
| Authentication  | Firebase Authentication (`firebase-auth`)                                                                                | Email/password accounts.                                                                     |
| Remote database | Cloud Firestore (`firebase-firestore` via BoM `34.17.0`)                                                                 | Server data, security rules, live listeners.                                                 |
| Local database  | SQLite via `SQLiteOpenHelper` (`AppDatabase`)                                                                            | Offline cache, outbox, sync log, offline sign-in verifier.                                   |
| Background work | WorkManager `2.9.1`                                                                                                      | Delivers queued data when the network is available.                                          |
| Secure storage  | `androidx.security:security-crypto 1.1.0-alpha06` (EncryptedSharedPreferences)                                           | Holds a waiting offline registration (including its password).                               |
| Cryptography    | PBKDF2 + Android Keystore HMAC-SHA256                                                                                    | Offline sign-in verifier (`PasswordHasher`).                                                 |
| Payments        | Safaricom Daraja REST API over `HttpURLConnection`                                                                       | STK push and STK query.                                                                      |
| Printing        | `WebView` + `PrintManager`                                                                                               | Print / Save-as-PDF of reports and registration details.                                     |
| Build           | Gradle Kotlin DSL, Android Gradle Plugin `9.4.1`, version catalog (`libs.versions.toml`), Google Services plugin `4.5.0` | Dependency management.                                                                       |
| Testing libs    | JUnit 4.13.2, AndroidX JUnit, Espresso                                                                                   | Declared; no test sources were provided (see [Section 12](#12-testing-and-troubleshooting)). |

---

## 3. Architecture

### 3.1 Overview

The app is a **single-module, activity-per-tab** application with an **offline-first data layer**.

- **Student side:** each bottom-bar tab is its own `Activity` (`HomeActivity`, `LibraryTabActivity`, `HostelActivity`, `PaymentActivity`, `ProfileActivity`). Sub-screens inside Library and Hostel are `Fragment`s (extending `ListScreenFragment`) shown in a `fragmentContainer`.
- **Admin side:** **one** Activity (`AdminMainActivity`) swaps five Fragments (extending `AdminScreenFragment`). List screens are `DialogFragment`s built from one shared base (`BaseListDialog`).
- **Data:** reads are mostly **Firestore snapshot listeners** (students) or one-shot `get()` calls (admin). Writes made by students for profile edits, book requests and hostel bookings go through **SQLite + Outbox + SyncWorker**. Payments and admin writes go straight to Firestore.
- **Security:** Firestore rules enforce roles. Admin status = a document at `admins/{uid}`.

```mermaid
flowchart TB
    subgraph Phone["Android app"]
        UI["Activities / Fragments<br/>(Home, Library, Hostel, Payments, Profile, Admin)"]
        Session["SessionUser / OfflineSession / AuthGuard"]
        Repo["Repositories<br/>Profile, BookRequest, HostelBooking"]
        SQL[("SQLite scholar_school.db<br/>profile, book_requests, hostel_bookings,<br/>outbox, sync_log, offline_auth")]
        Notifier["DataChangeNotifier"]
        Worker["SyncWorker + SyncScheduler"]
        Pay["PaymentTracker + DarajaClient"]
        Enc[("EncryptedSharedPreferences<br/>PendingRegistrationStore")]
    end
    subgraph Firebase
        Auth["Firebase Auth"]
        FS[("Cloud Firestore + Security Rules")]
    end
    Daraja["Safaricom Daraja API"]

    UI --> Session
    UI --> Repo --> SQL
    Repo --> Notifier --> UI
    Repo -->|enqueue| Worker
    Worker --> SQL
    Worker -->|create docs| FS
    Worker --> Enc
    Worker --> Auth
    UI -->|snapshot listeners| FS
    UI --> Pay --> Daraja
    Pay -->|outcome transaction| FS
    Session --> Auth
```

### 3.2 Patterns used

| Pattern                                                      | Where                                                                                                                                                           |
| ------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Outbox pattern                                               | `Data/Outbox`, `Sync/SyncWorker`                                                                                                                                |
| Idempotent writes (local UUID becomes Firestore document id) | `BookRequestRepository`, `HostelBookingRepository`, `SyncWorker.pushCreate`                                                                                     |
| Repository                                                   | `ProfileRepository`, `BookRequestRepository`, `HostelBookingRepository`, `OfflineAuthRepository`, `AdminRepo`, `LibraryRepository`                              |
| Observer                                                     | `DataChangeNotifier`, `PaymentsViewModel.Listener`                                                                                                              |
| ViewModel (rotation-safe shared state)                       | `PaymentsViewModel` (shared by Payments, Home, Profile and the dialogs)                                                                                         |
| Template method / inheritance                                | `ListScreenFragment` → `HostelBaseFragment` → six hostel screens; `AdminScreenFragment` → five admin tabs; `BaseListDialog` → ten admin lists                   |
| Builder-from-description forms                               | `FormBuilder`                                                                                                                                                   |
| State machine                                                | `PaymentRecord.canTransition` (mirrored in Firestore rules)                                                                                                     |
| Pure helpers (no Android code, unit-testable)                | `HostelData`, and the `PURE-HELPERS` blocks in `HomeActivity`, `BorrowedBooksFragment`, `MyRequestsFragment`, `FindBookFragment`, `BorrowRequestDialogFragment` |
| Defence in depth                                             | `OnlineOnlyGuard`, Firestore rules, `AuthGuard`                                                                                                                 |

---

## 4. Directory Structure

> **Note:** the files were supplied without folder paths. The layout below is **inferred from each file's `package` declaration** and the usual Android layout. Confirm against your repository.

```
MobileScholarSchool/
├── build.gradle.kts              # Root build file (plugins declared apply false)
├── settings.gradle.kts           # Repositories, rootProject.name, include(":app")
├── gradle/libs.versions.toml     # Version catalog (AGP, Material, AppCompat, Firebase Auth...)
├── gradle.properties, gradlew, gradlew.bat, local.properties (local only)
├── firestore.rules               # Firestore security rules (publish to Firebase)
└── app/
    ├── build.gradle.kts          # Module config and dependencies
    ├── google-services.json      # Firebase client config (see Security)
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/example/mobilescholarschool/
        │   ├── ScholarApp.java
        │   ├── Splash/       SplashActivity
        │   ├── Onboarding/   OnboardingActivity, OnboardingAdapter, OnboardingItem, OnboardingPageIndicator
        │   ├── SignIn/       SignInActivity
        │   ├── SignUp/       SignUpActivity
        │   ├── HomeTab/      HomeActivity
        │   ├── LibraryTab/   LibraryTabActivity, FindBookFragment, BorrowRequestDialogFragment,
        │   │                 MyRequestsFragment, BorrowedBooksFragment, Book, LibraryRepository
        │   ├── HostelTab/    HostelActivity, HostelBaseFragment, HostelData, HostelSearchFragment,
        │   │                 HostelLocationFragment, HostelSharingFragment, HostelRoomTypeFragment,
        │   │                 HostelBudgetFragment, HostelCustomSearchFragment
        │   ├── PaymentsTab/  PaymentActivity, PaymentsViewModel, PaymentTracker, DarajaClient,
        │   │                 PaymentRecord, PaymentFormat, TransactionHistoryDialogFragment,
        │   │                 RegistrationDetailsDialogFragment, NotificationsDialogFragment,
        │   │                 MpesaConfig  (NOT PROVIDED, see 7.2)
        │   ├── ProfileTab/   ProfileActivity
        │   ├── Components/   AuthGuard, BottomNavHelper, SwipeNavigator, SkeletonView, ListScreenFragment,
        │   │                 SessionUser, ConnectivityHelper, OfflineBanner, OnlineReauthDialog,
        │   │                 PasswordToggle, PendingRegistrationStore, OnboardingPrefs
        │   ├── Data/         AppDatabase, DbExecutor, DataChangeNotifier, Outbox, SyncState, SyncLog,
        │   │                 ProfileRepository, BookRequestRepository, HostelBookingRepository,
        │   │                 OfflineAuthRepository
        │   ├── Security/     OfflineAuthManager, OfflineSession, PasswordHasher, SignInErrorMapper,
        │   │                 OnlineOnlyGuard
        │   ├── Sync/         SyncScheduler, SyncWorker
        │   └── Admin/        AdminMainActivity, AdminSignUpActivity, AdminSession, AdminNavHelper,
        │                     AdminSwipeNavigator, AdminScreenFragment, AdminRepo, AdminUi, FormBuilder,
        │                     BaseListDialog, PaymentIndex, ReportHelper, PrintHelper,
        │                     Library/Hostel/Payments/Departments/SystemAdminFragment,
        │                     Book/BookRequest/Loan/Hostel/Room/Booking/Fee/Department/Student/
        │                     StudentDetail/TransactionListDialog
        └── res/  layout/, menu/, values/ (strings, admin_strings, arrays, colors, dimens, styles, themes),
                  drawable/ (backgrounds, icons)
```

### 4.1 Responsibilities by package

#### Root

| File         | Responsibility                                                                                                                                                                                           |
| ------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `ScholarApp` | `Application` class. Registers a network callback: on connectivity it calls `SyncScheduler.kick()` and announces `OfflineBanner.EVENT_CONNECTIVITY` through `DataChangeNotifier`. Never signs anyone in. |

#### `Splash`, `Onboarding`

| File                                  | Responsibility                                                                                                                    |
| ------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------- |
| `SplashActivity`                      | 5-second splash. `SessionUser.hasSession()` true → Home, otherwise Onboarding (every launch while signed out).                    |
| `OnboardingActivity`                  | `ViewPager2` with four pages built in `buildPages()`; Skip / Sign In / Sign Up. Sign In and Sign Up appear on the last page only. |
| `OnboardingAdapter`, `OnboardingItem` | Pager adapter and the page data holder (resource ids).                                                                            |
| `OnboardingPageIndicator`             | Custom `View` that draws dots and a pill from the pager's scroll position every frame.                                            |

#### `SignIn`, `SignUp`

| File             | Responsibility                                                                                                                                                                                                            |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `SignInActivity` | Decision order: pending offline registration → offline check → Firebase → (network failure only) offline fallback. Enrolls/refreshes the offline verifier after an online success.                                        |
| `SignUpActivity` | Validates the form. Online: creates the Firebase user then writes `users/{uid}` (rolling the user back if the profile write fails). Offline: saves the registration encrypted and schedules sync. Links to admin sign-up. |

#### `Components` (shared building blocks)

| File                                                                                  | Responsibility                                                                                                                                      |
| ------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------- |
| `SessionUser`                                                                         | The one answer to "who is using the app?". Real uid, offline-session uid, or provisional `local-<uuid>`. Also the single complete `signOut()`.      |
| `AuthGuard`                                                                           | Redirects to Sign In when there is no session.                                                                                                      |
| `BottomNavHelper`                                                                     | Floating pill nav (inner class `PillNav`), spring interpolator, tab → Activity mapping, swipe hand-off extras, temporary `SwipeTiming` diagnostics. |
| `SwipeNavigator`                                                                      | Drag-to-switch-tab for the student Activities: drag tracking, spring exit/return, skeleton preview, entrance reveal.                                |
| `SkeletonView`                                                                        | Canvas-drawn shimmering placeholder shown during swipes.                                                                                            |
| `ListScreenFragment`                                                                  | Base for full-screen Fragments: title bar, fixed `header`, scrolling `list`, helpers (`addCard`, `addBanner`, `makeText`...).                       |
| `OfflineBanner`, `OnlineReauthDialog`                                                 | "Offline mode" strip; "back online, sign in to sync" password prompt.                                                                               |
| `ConnectivityHelper`, `PasswordToggle`, `PendingRegistrationStore`, `OnboardingPrefs` | Online check; show/hide-password icon; encrypted pending registration; "intro seen" flag (see 14.1).                                                |

#### `Data`

| File                                                                    | Responsibility                                                                                            |
| ----------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------- |
| `AppDatabase`                                                           | SQLite helper (version 2), six tables, `rekeyUid`, `deleteAllFor`, `clearSyncedFor`, `clearSyncedExcept`. |
| `DbExecutor`                                                            | Single background thread; results posted to the main thread.                                              |
| `DataChangeNotifier`                                                    | Hand-made "table changed" broadcast to open screens.                                                      |
| `Outbox`                                                                | The to-do list for the sync worker (pointer rows, `UNIQUE(entity, entity_id, op)`).                       |
| `SyncState`, `SyncLog`                                                  | `pending_sync` / `synced` / `failed`; persisted diary (trimmed to 500 rows).                              |
| `ProfileRepository`, `BookRequestRepository`, `HostelBookingRepository` | Local reads/writes and server mirroring.                                                                  |
| `OfflineAuthRepository`                                                 | Storage only for the offline sign-in verifier.                                                            |

#### `Security`

| File                 | Responsibility                                                                                                                          |
| -------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `OfflineAuthManager` | Policy: enrol, verify, rate-limit, expire, revoke.                                                                                      |
| `PasswordHasher`     | PBKDF2 (210,000 iterations; HmacSHA256 on API 26+, SHA-1 below) then HMAC-SHA256 with a Keystore key ("pepper"). Constant-time compare. |
| `OfflineSession`     | In-memory local session: 15 min idle / 8 h max, measured with `elapsedRealtime`.                                                        |
| `SignInErrorMapper`  | Sorts Firebase failures into kinds (network, wrong credentials, disabled, not found...).                                                |
| `OnlineOnlyGuard`    | Gate before sensitive actions (payments): blocks offline sessions and forces a `getIdToken(true)` round trip.                           |

#### `Sync`

| File            | Responsibility                                                                                                                                                                                              |
| --------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `SyncScheduler` | `enqueue()` (KEEP, no duplicates) and `kick()` (REPLACE, run now). Constraint: network connected; exponential backoff from 30 s.                                                                            |
| `SyncWorker`    | Job 1: finish a pending registration, re-key provisional rows. Job 2: drain the outbox (profile upsert, book request, hostel booking). Sorts failures into temporary (retry) and permanent (mark `failed`). |

#### `HomeTab`, `LibraryTab`, `HostelTab`, `PaymentsTab`, `ProfileTab`

See [Section 5](#5-features-and-implementation-status).

#### `Admin`

| File                                                                      | Responsibility                                                                                |
| ------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------- |
| `AdminMainActivity`                                                       | Admin shell; swaps five Fragments; re-checks admin status in `onStart`.                       |
| `AdminSession`                                                            | "Admin = document at `admins/{uid}`"; redirect helpers; account-status normalising.           |
| `AdminRepo`                                                               | **Every admin write** (business rules in one place, transactions for multi-document changes). |
| `BaseListDialog`                                                          | One generic "load → cards → search/filter → tap" list screen.                                 |
| `FormBuilder`                                                             | Builds add/edit dialogs from `.text() .choice() .multi() .date() .show()`.                    |
| `PaymentIndex`                                                            | Reads all payments once and indexes paid totals by student (defines "registered").            |
| `ReportHelper`, `PrintHelper`                                             | Text reports with Share; HTML table printed via `WebView`/`PrintManager`.                     |
| `AdminNavHelper`, `AdminSwipeNavigator`, `AdminUi`, `AdminScreenFragment` | Admin copy of nav and swipe; view helpers; shared tab shell.                                  |

---

## 5. Features and Implementation Status

Legend: ✅ implemented, 🟡 partial, ⬜ not implemented / planned (recommendation only).

### 5.1 Student features

| Feature                                | Status       | How it works                                                                                                                         | Main classes                                           |
| -------------------------------------- | ------------ | ------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------ |
| Onboarding                             | ✅           | 4-page pager, indicator, Skip/Sign In/Sign Up.                                                                                       | `OnboardingActivity`                                   |
| Sign-up (online)                       | ✅           | Firebase user, then `users/{uid}`; deletes the user if the profile write fails; 15 s timeout.                                        | `SignUpActivity`                                       |
| Sign-up (offline)                      | ✅           | Registration saved encrypted + provisional uid; Home runs in "waiting" mode; `SyncWorker` creates the account and re-keys rows.      | `SignUpActivity`, `SyncWorker`, `SessionUser`          |
| Sign-in (online/offline)               | ✅           | See [9.1](#91-sign-in).                                                                                                              | `SignInActivity`, `OfflineAuthManager`                 |
| Home dashboard                         | ✅           | Four expandable cards: fees, library, hostel, unit registration, each live from Firestore.                                           | `HomeActivity`                                         |
| Notification bell on Home              | 🟡           | Shows a "No new notifications" toast only. Real notifications exist on the Payments tab.                                             | `HomeActivity`                                         |
| Unit registration card                 | 🟡           | Headline follows payments; details read `unitRegistrations`, which **no screen in this repo can create** (rules: `write: if false`). | `HomeActivity`                                         |
| Registration deadline                  | 🟡           | Read from `settings/registration`; no admin screen sets it.                                                                          | `HomeActivity`                                         |
| Library: find a book                   | ✅           | Catalogue loaded once, A-Z, live filter by title/author/ISBN.                                                                        | `FindBookFragment`, `LibraryRepository`                |
| Library: request a book                | ✅           | Validated form (ISBN checksum, ≤30-day loan, dates); saved locally then synced.                                                      | `BorrowRequestDialogFragment`, `BookRequestRepository` |
| Library: my requests                   | 🟡           | Tabs, merges server and local rows. **Possible rendering bug**, see [14.1](#141-current-limitations).                                | `MyRequestsFragment`                                   |
| Library: borrowed books                | 🟡           | Borrowed / Overdue / Returned tabs. Same possible bug.                                                                               | `BorrowedBooksFragment`                                |
| Library counters                       | ✅           | Borrowed, Pending (server + unsent local), Overdue; each opens its list.                                                             | `LibraryTabActivity`                                   |
| Hostel: six search screens             | ✅           | Find, Location, Sharing, Room type, Budget (with 20% "little over budget"), Custom search.                                           | `HostelBaseFragment` + subclasses, `HostelData`        |
| Hostel booking                         | ✅           | Confirm dialog, then Fragment Result to the Activity, saved locally, synced; one active booking at a time.                           | `HostelActivity`, `HostelBookingRepository`            |
| Payments (M-PESA STK, sandbox)         | ✅ (sandbox) | See [9.4](#94-m-pesa-payment).                                                                                                       | `PaymentActivity`, `PaymentTracker`, `DarajaClient`    |
| Transactions, bell, registration print | ✅           | Dialogs read the shared `PaymentsViewModel`; print via WebView.                                                                      | `*DialogFragment` classes                              |
| Profile view/edit/print/sign out       | ✅           | Edits saved locally and synced; edit disabled in an offline session; print summary; sign-out warns about unsent items.               | `ProfileActivity`                                      |
| Account suspend/deactivate enforcement | ✅           | Home's profile listener shows a blocking dialog, then signs out. Rules also block new requests/bookings/payments.                    | `HomeActivity.enforceAccountStatus`                    |
| Swipe between tabs, pill nav           | ✅           | Spring physics + skeleton preview.                                                                                                   | `SwipeNavigator`, `BottomNavHelper`                    |

### 5.2 Admin features

| Feature                                                           | Status | Classes                                                                                          |
| ----------------------------------------------------------------- | ------ | ------------------------------------------------------------------------------------------------ |
| Admin sign-up with invite code                                    | ✅     | `AdminSignUpActivity` (creates auth user, then `admins/{uid}`; deletes the user if rules refuse) |
| Library: books CRUD, inventory                                    | ✅     | `BookListDialog`, `AdminRepo.saveBook/deleteBook`                                                |
| Library: approve/reject requests (issues loan in one transaction) | ✅     | `BookRequestListDialog`, `AdminRepo.approveRequest`                                              |
| Loans, mark returned (+ late fine), clear fine, update fines      | ✅     | `LoanListDialog`, `AdminRepo` (fine = KSh 10/day, `FINE_PER_DAY`)                                |
| Hostels and rooms CRUD                                            | ✅     | `HostelListDialog`, `RoomListDialog`                                                             |
| Applications: approve & allocate, move, reject, vacate            | ✅     | `BookingListDialog`, `AdminRepo.allocate/releaseBooking`                                         |
| Payments: list, search, verify, report                            | ✅     | `TransactionListDialog`, `ReportHelper`                                                          |
| Fees: per-student and "bill all"                                  | ✅     | `FeeListDialog`, `AdminRepo.saveFee/billMany`                                                    |
| Students: list, detail, edit, activate/suspend/deactivate         | ✅     | `StudentListDialog`, `StudentDetailDialog`                                                       |
| Departments & courses browser                                     | ✅     | `DepartmentListDialog` (discovered from student profiles plus `department_list`)                 |
| Registration report and printable lists                           | ✅     | `ReportHelper`, `PrintHelper`                                                                    |
| Admin editing of unit registrations / registration deadline       | ⬜     | Not present                                                                                      |
| Admin offline mode                                                | ⬜     | Admin reads/writes need connectivity                                                             |

---

## 6. Installation and Setup

### 6.1 Prerequisites

- **Android Studio** version that supports AGP `9.4.1` (a recent stable/Preview as required by that AGP).
- **JDK 11+** (project targets Java 11; the Gradle wrapper also expects a JDK, check `gradle/gradle-daemon-jvm.properties`).
- **Android SDK Platform 37**.
- A **Firebase project** with Authentication (Email/Password) and Firestore enabled.
- _(Optional)_ A **Safaricom Daraja sandbox** app for payments.
- A device/emulator on API 24+ (Keystore-backed offline sign-in needs API 23+; hashing is stronger on API 26+).

### 6.2 Steps

```bash
# 1. Clone
git clone <your-repository-url>
cd MobileScholarSchool

# 2. Create local.properties if Android Studio has not (path is machine-specific)
#    sdk.dir=/path/to/Android/Sdk

# 3. Place YOUR Firebase client file
#    Firebase Console > Project settings > Your apps > google-services.json  ->  app/google-services.json
```

1. **Firebase Authentication:** Console → Build → Authentication → Sign-in method → enable **Email/Password**.
2. **Firestore:** Console → Firestore Database → create a database.
3. **Publish rules:** copy `firestore.rules` (shipped with the project) into Firestore → Rules → Publish. _The app shows "Permission denied" errors until this is done._
4. **Create an admin invite code:** in Firestore, create the collection `adminInvites` with a **document whose ID is the code** (4-40 characters from `A-Z a-z 0-9 _ -`). Any fields are fine. Rules can _check_ it exists but nobody can read it from the app.
5. **Seed data** (collections the app only reads, plus ones admins fill in): see [8.2](#82-firestore-collections). Easiest: sign up an admin, then use the admin console to add books, hostels, rooms and fees.
6. **Create `MpesaConfig.java`** (see [7.2](#72-mpesa-configuration-not-in-the-repo)) if you want payments.
7. Sync Gradle in Android Studio, then **Run**.

Command line alternative:

```bash
./gradlew assembleDebug        # Windows: gradlew.bat assembleDebug
./gradlew installDebug
```

---

## 7. Configuration

### 7.1 Files

| File                                           | Purpose                                                                                                  |
| ---------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| `app/google-services.json`                     | Firebase project/app identifiers and a client API key. Generated by Firebase; **replace with your own**. |
| `local.properties`                             | Local Android SDK path. Do not commit.                                                                   |
| `gradle/libs.versions.toml`                    | Version catalog.                                                                                         |
| `firestore.rules`                              | Server-side authorization.                                                                               |
| `res/values/arrays.xml`                        | `department_list`, `course_list` used by sign-up, profile edit and admin student edit.                   |
| `AdminRepo.FINE_PER_DAY`, `AdminRepo.MAX_DOCS` | Late fine (KSh 10/day) and per-list read cap (1000).                                                     |

### 7.2 MPESA configuration (not in the repo)

`DarajaClient` and `PaymentActivity` reference a class `MpesaConfig` that **was not among the supplied files**. From its usage it must expose the members below. This is a _template inferred from code_, so confirm against your own file:

```java
package com.example.mobilescholarschool.PaymentsTab;

final class MpesaConfig {
    static final String BASE_URL        = "https://sandbox.safaricom.co.ke"; // sandbox host
    static final String CONSUMER_KEY    = "YOUR_SANDBOX_CONSUMER_KEY";
    static final String CONSUMER_SECRET = "YOUR_SANDBOX_CONSUMER_SECRET";
    static final String SHORTCODE       = "YOUR_SANDBOX_SHORTCODE";
    static final String PASSKEY         = "YOUR_SANDBOX_PASSKEY";
    static final String CALLBACK_URL    = "https://example.com/callback"; // required by Daraja, unused by app polling

    static boolean isConfigured() { /* true when the values above are real */ return false; }
    private MpesaConfig() { }
}
```

> **Never commit real keys.** Add `MpesaConfig.java` to `.gitignore` and commit an `MpesaConfig.java.example` instead.

### 7.3 Development vs production

There is **no build-variant separation** in the repo. `mode` is hard-coded to `"sandbox"` in `PaymentActivity`, and the Firestore rules only accept `mode == 'sandbox'` payments. A production setup does not exist yet (see [14](#14-limitations-improvements-and-roadmap)).

---

## 8. Database Design

### 8.1 Local SQLite (`scholar_school.db`, version 2)

| Table             | Purpose                                                              | Key columns                                                                                                            |
| ----------------- | -------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `profile`         | Local copy of `users/{uid}`                                          | `uid` PK, names, `sync_state`, `updated_local_millis` (race guard)                                                     |
| `book_requests`   | Requests made on the phone                                           | `local_id` PK (also the Firestore doc id), `uid`, dates, `sync_state`                                                  |
| `hostel_bookings` | Bookings made on the phone, plus mirror of server bookings           | `local_id` PK, `hostel_id`, `room_id`, `rent_per_month`, `status`, `sync_state`                                        |
| `outbox`          | Pointers to rows still to send                                       | `entity`, `entity_id`, `op`, `attempts`; `UNIQUE(entity, entity_id, op)`                                               |
| `sync_log`        | Persisted sync diary (max 500 rows)                                  | `level`, `tag`, `message`                                                                                              |
| `offline_auth`    | Salted, Keystore-peppered password **verifier** (never the password) | `email` UNIQUE, `salt`, `verifier`, `failed_attempts`, `locked_until_millis`, `last_online_millis`, `last_seen_millis` |

Migrations: `onUpgrade` only adds (v1→v2 added `offline_auth`); it never drops tables so unsent work is never destroyed.

**Sync states:** `pending_sync` (server does not know) → `synced` (server has it) or `failed` (server refused; `sync_error` explains).

**Conflict policy:** _local edits win until delivered._ `ProfileRepository.saveFromServer` will not overwrite a `pending_sync` row; `markSyncedIfUnchanged` only marks synced if `updated_local_millis` is still what the worker saw.

### 8.2 Firestore collections

Derived from code and `firestore.rules`.

| Collection / doc          | Key fields                                                                                                                                                                                     | Who may read | Who may write                                                                                                                                                               |
| ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `users/{uid}`             | `fullName, idNumber, registrationNo, email, gender, department, course, createdAt, updatedAt, registrationStatus, registeredAt, registeredByPaymentId, accountStatus`                          | owner, admin | create: owner (fixed field set); update: owner (profile fields), owner (registration fields, tied to a `success` payment via `getAfter`), admin (profile + `accountStatus`) |
| `admins/{uid}`            | `fullName, email, inviteCode, createdAt`                                                                                                                                                       | owner        | create only, with a valid invite code and no existing `users` doc                                                                                                           |
| `adminInvites/{code}`     | any                                                                                                                                                                                            | nobody       | nobody (created in console)                                                                                                                                                 |
| `books/{id}`              | `title, author, isbn, category, shelfLocation, totalCopies, copiesAvailable, createdAt`                                                                                                        | signed in    | admin                                                                                                                                                                       |
| `loans/{id}`              | `studentUid, studentIdNumber, bookId, bookTitle, author, isbn, borrowDate, issuedAt, dueDate, returnedAt (null = out), fineAmount, requestId`                                                  | owner, admin | admin                                                                                                                                                                       |
| `bookRequests/{id}`       | nine student fields + admin `status, decidedAt, decidedBy, loanId, adminNote`                                                                                                                  | owner, admin | create: owner; update: admin, only while `pending`                                                                                                                          |
| `hostels/{id}`            | `name, locationType, area, wardenName, facilities[], active`                                                                                                                                   | signed in    | admin                                                                                                                                                                       |
| `rooms/{id}`              | `hostelId, roomNumber, roomType, sharing, rentPerMonth, capacity, slotsAvailable`                                                                                                              | signed in    | admin                                                                                                                                                                       |
| `hostelBookings/{id}`     | ten student fields + admin `roomNumber, checkInDate, decidedAt, decidedBy`                                                                                                                     | owner, admin | create: owner (validated against real room/hostel); update: admin                                                                                                           |
| `feeAccounts/{uid}`       | `totalBilled, dueDate, studentIdNumber, updatedAt`                                                                                                                                             | owner, admin | admin                                                                                                                                                                       |
| `unitRegistrations/{id}`  | `studentUid, semester, unitCode, status`                                                                                                                                                       | owner, admin | **nobody**                                                                                                                                                                  |
| `settings/{id}`           | e.g. `registration.deadline`                                                                                                                                                                   | signed in    | **nobody**                                                                                                                                                                  |
| `payments/{id}`           | `studentUid, studentIdNumber, phone, amount, status, mode, checkoutRequestId, merchantRequestId, resultCode, resultDesc, verification, createdAt, updatedAt, verified, verifiedAt, verifiedBy` | owner, admin | create/updates by owner (state machine); verify by admin                                                                                                                    |
| `unmatchedCallbacks/{id}` | n/a                                                                                                                                                                                            | admin        | nobody                                                                                                                                                                      |

```mermaid
erDiagram
    USERS ||--o{ PAYMENTS : "studentUid"
    USERS ||--o| FEEACCOUNTS : "doc id = uid"
    USERS ||--o{ BOOKREQUESTS : "studentUid"
    USERS ||--o{ LOANS : "studentUid"
    USERS ||--o{ HOSTELBOOKINGS : "studentUid"
    BOOKREQUESTS ||--o| LOANS : "loanId / requestId"
    BOOKS ||--o{ LOANS : "bookId"
    HOSTELS ||--o{ ROOMS : "hostelId"
    ROOMS ||--o{ HOSTELBOOKINGS : "roomId"
    HOSTELS ||--o{ HOSTELBOOKINGS : "hostelId"
```

**Derived rules (not stored):**

- _Registered_ = at least one `success` payment. (The student side also accepts `users.registrationStatus == "registered"`.)
- _Outstanding balance_ = `feeAccounts.totalBilled` − sum of **successful** payments (computed on Home and in admin).
- _Overdue_ = not returned **and** due **day** has passed (due today is not overdue).

**Stock bookkeeping:** `copiesAvailable` and `slotsAvailable` are changed only by admin **transactions** (`approveRequest`, `markReturned`, `allocate`, `releaseBooking`, `saveBook`, `saveRoom`). Student booking requests do **not** reduce free places; the admin's approval does.

---

## 9. Application Workflows

### 9.1 Sign-in

```mermaid
flowchart TD
    A[Tap Sign In] --> B{Valid form?}
    B -- no --> X[Show field error]
    B -- yes --> C{Offline registration waiting for these credentials?}
    C -- yes --> D[Explain: account will be created when online]
    C -- no --> E{Phone online?}
    E -- no --> L[Local verifier check]
    E -- yes --> F[Firebase signInWithEmailAndPassword]
    F -- success --> G[End offline session, enrol verifier, clear other students' synced rows, go Home]
    F -- network failure --> L
    F -- account disabled/deleted --> H[Delete verifier, no offline fallback]
    F -- wrong credentials --> I{Rejected password matches local verifier?}
    I -- yes --> J[Password changed on server: delete verifier]
    I -- no --> K[Just a typo: keep verifier]
    L --> M{Result}
    M -- OK --> N[Start in-memory OfflineSession, go Home]
    M -- wrong --> O[Count failure, 5 free tries then doubling lock 30s to 15min]
    M -- hard limit 12 / expired 14 days --> P[Require online sign-in]
```

**Key rule:** only a _network_ failure may fall back to offline sign-in. A server answer is never overridden by a local guess.

### 9.2 Offline request → delivery

```mermaid
sequenceDiagram
    participant S as Student
    participant R as Repository (SQLite)
    participant O as Outbox
    participant W as SyncWorker
    participant F as Firestore
    S->>R: Submit request (UUID local_id)
    R->>R: One transaction: insert row + outbox entry
    R->>W: SyncScheduler.enqueue() (waits for network)
    Note over W: Network returns (ScholarApp.kick)
    W->>O: Read this student's items
    W->>F: set(doc id = local_id)
    alt Success or already there
        W->>R: markSynced, remove outbox row
    else Permission denied and not on server
        W->>R: markFailed(reason), remove outbox row
    else Timeout / offline
        W->>O: record failure, return retry (backoff)
    end
    F-->>S: Snapshot listener shows admin decisions later
```

`pushCreate` treats `PERMISSION_DENIED` carefully: a retry of an already-created document looks like a forbidden _update_, so it first checks whether the document exists before declaring failure.

### 9.3 Offline sign-up

1. `SignUpActivity` saves the form (including password) in `PendingRegistrationStore` (encrypted) and a **provisional id** (`local-<uuid>`).
2. Home runs in a "waiting for account" mode. Library/Hostel work against local data.
3. `SyncWorker` (registration job runs **before** the outbox): creates the Firebase user (or signs in if it already exists), writes `users/{uid}`, calls `AppDatabase.rekeyUid(provisional → real)`, clears the pending store.
4. The student stays signed in; an `AuthStateListener` in Home triggers `recreate()`.
5. Permanent failure → `SessionUser.setRegistrationError`, Home offers **Start over**.

### 9.4 M-PESA payment

```mermaid
sequenceDiagram
    participant U as Student
    participant A as PaymentActivity
    participant G as OnlineOnlyGuard
    participant FS as Firestore
    participant T as PaymentTracker
    participant D as Daraja
    U->>A: Continue & Pay
    A->>A: Validate inputs, check no recent pending payment
    A->>G: requireServerAuth (forces getIdToken(true))
    G-->>A: proceed
    A->>FS: create payments/{id} status=pending
    A->>T: startPayment
    T->>D: OAuth token, then STK push
    D-->>U: PIN prompt on phone
    T->>FS: save CheckoutRequestID
    loop every 5s (first 2 min) then 15s, up to 5 min
        T->>D: STK query
        D-->>T: still processing / final ResultCode
    end
    T->>FS: ONE transaction: payment outcome (+ users.registrationStatus on success)
    FS-->>A: snapshot listener, result dialog, status chip flips
```

**Golden rule (`PaymentTracker`):** `success / failed / cancelled / timeout` is written **only** when Daraja itself said so (or the push provably never left the phone). Slowness or being offline leaves the payment `pending`. States are enforced by `PaymentRecord.canTransition` and mirrored in the rules.

| Result code              | Meaning in the app                                                 |
| ------------------------ | ------------------------------------------------------------------ |
| 0                        | success (registers the student)                                    |
| 1032                     | cancelled                                                          |
| 1037                     | timeout, shown as "not completed" (may still become success later) |
| 4999 / "being processed" | keep waiting                                                       |
| 1, 2001, 1001            | failed with friendly messages (balance, PIN, request already open) |

### 9.5 Admin approvals

- **Approve book request:** find the catalogue book (ISBN → title+author → author), then one transaction: re-read request and book, require `pending` and stock > 0, create `loans/{id}`, decrement stock, mark the request `approved`.
- **Approve hostel application:** pick a free room in the _same_ hostel and a check-in date; transaction moves free places between old and new rooms and updates the booking.
- **Verify payment:** only a `success` payment with `resultCode == 0`.

---

## 10. APIs and Integrations

| Integration             | Purpose                  | Communication                                                                                                  | Notes                                                       |
| ----------------------- | ------------------------ | -------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| Firebase Authentication | Accounts                 | Firebase SDK                                                                                                   | Errors normalised by `SignInErrorMapper`.                   |
| Cloud Firestore         | Data + rules             | SDK: snapshot listeners, `get()`, transactions, write batches, `count()` aggregates (`AggregateSource.SERVER`) | Many admin lists are capped at 1000 documents (`MAX_DOCS`). |
| Safaricom Daraja        | STK push + status query  | `HttpURLConnection` (20 s timeouts), JSON via `org.json`, executed on `PaymentTracker`'s thread pool           | See below.                                                  |
| Android Keystore        | Hardware-backed HMAC key | `KeyGenerator`/`Mac`                                                                                           | Fail-closed if unavailable.                                 |
| WorkManager             | Reliable background sync | `OneTimeWorkRequest`, unique work `data_sync`                                                                  | Network constraint, exponential backoff.                    |
| Android Print Framework | Print / Save as PDF      | `WebView.createPrintDocumentAdapter`                                                                           | No permission needed.                                       |

### Daraja operations (`PaymentsTab/DarajaClient.java`)

| Operation | Endpoint                                               | Auth                                                                           |
| --------- | ------------------------------------------------------ | ------------------------------------------------------------------------------ |
| Get token | `GET /oauth/v1/generate?grant_type=client_credentials` | Basic (key:secret)                                                             |
| STK push  | `POST /mpesa/stkpush/v1/processrequest`                | Bearer token; password = Base64(shortcode + passkey + timestamp), Nairobi time |
| STK query | `POST /mpesa/stkpushquery/v1/query`                    | Bearer token                                                                   |

Error handling: 4xx or non-zero `ResponseCode` = "provably not sent" (real failure); 5xx or dropped connection = "maybe sent" (recorded as _not completed_, never _failed_); unreadable result codes are treated as "keep waiting".

Safaricom's normal **callback** is not used (a phone has no public URL). The code comment mentions a "Java server" for callbacks and a collection `unmatchedCallbacks`, but **no such server exists in the supplied files**.

---

## 11. Security

### 11.1 Implemented

| Area                 | Measure                                                                                                                                                                                               |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Authorization        | Firestore rules per collection; admin = `admins/{uid}` document; admin sign-up needs a server-checked invite code; admin records are immutable from the app.                                          |
| Field allow-lists    | Create/update rules use `hasOnly/hasAll`, server clock (`== request.time`) and type/length validation.                                                                                                |
| Account control      | `accountStatus` blocks new requests, bookings and payments; Home signs the student out.                                                                                                               |
| Booking integrity    | `validBooking()` cross-checks room, hostel, rent and free slots against real documents.                                                                                                               |
| Offline sign-in      | PBKDF2 (210k iterations), per-student salt, Keystore pepper, constant-time compare, persisted lockouts (5 free tries, doubling lock to 15 min, hard stop at 12), 14-day expiry, clock-rollback guard. |
| Offline session      | Memory only, no token, `FirebaseAuth` stays signed-out, so server rules still deny server actions.                                                                                                    |
| Sensitive actions    | `OnlineOnlyGuard` before payments.                                                                                                                                                                    |
| Pending registration | AES-256 `EncryptedSharedPreferences`; discarded if no longer wanted (stops "ghost auto-login").                                                                                                       |
| Account isolation    | `clearSyncedExcept` on sign-in; `clearSyncedFor` and complete `SessionUser.signOut`; `PaymentsViewModel` resets when the uid changes.                                                                 |
| Output safety        | Printed HTML is escaped with `TextUtils.htmlEncode`.                                                                                                                                                  |
| Passwords            | `char[]` wiped after hashing in the offline paths.                                                                                                                                                    |

### 11.2 Weaknesses / not implemented

| Risk                                          | Detail                                                                                                                                                            | Status                                     |
| --------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------ |
| **Payment trust**                             | The _client_ writes `success`; rules only check consistency, not that money moved. A tampered app can fake a success and register itself.                         | Known, documented in code; needs a server. |
| **Daraja secrets in the APK**                 | Consumer key/secret/passkey compiled into the app.                                                                                                                | Acceptable for sandbox only.               |
| Firebase API key in `google-services.json`    | Normal for Firebase, but should be restricted in Google Cloud Console (package name + SHA-1) and protected by rules.                                              | Recommended.                               |
| Offline password in prefs                     | A pending registration stores the plaintext password (encrypted at rest) until delivery.                                                                          | Accepted trade-off; minimise lifetime.     |
| Verification of admin signed-in-ness offline  | `AdminMainActivity` keeps an admin who is offline (answer `null`); rules still protect server data.                                                               | By design.                                 |
| Suspended student offline                     | Cannot be blocked until the app next reaches Firestore.                                                                                                           | Inherent to offline mode.                  |
| No App Check, no rate limiting on server side |                                                                                                                                                                   | Recommended.                               |
| `allowBackup="true"`                          | Local DB may be backed up; Keystore key will not restore (handled by `KeyUnavailableException`), but check `backup_rules`/`data_extraction_rules` (not supplied). | Needs confirmation.                        |

---

## 12. Testing and Troubleshooting

### 12.1 Testing

- Dependencies for JUnit, AndroidX JUnit and Espresso are declared, but **no test source files were supplied**.
- The code is **deliberately test-friendly**: `HostelData` and the blocks between `PURE-HELPERS-BEGIN/END` markers are plain Java (ISBN checksum, overdue/date maths, money/status formatting, hostel matching). They can be unit tested with no emulator.

```bash
./gradlew testDebugUnitTest            # local unit tests
./gradlew connectedDebugAndroidTest    # instrumented tests (device/emulator)
```

Suggested first tests: `BorrowRequestDialogFragment.isValidIsbn`, `BorrowedBooksFragment.daysUntil/loanState`, `HostelData.entries/parseRent`, `PaymentRecord.canTransition`, `HomeActivity.feeHeadline/summarizeUnits`.

### 12.2 Common problems

| Symptom                                                     | Likely cause                                                                                                | Fix                                                                                      |
| ----------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------- |
| "Permission denied. Publish the updated firestore.rules..." | Rules not published, or not signed in as admin                                                              | Publish `firestore.rules`; check `admins/{uid}` exists.                                  |
| Admin sign-up says "invite code was not accepted"           | No `adminInvites/{code}` document, or the account is already a student (`users/{uid}` exists)               | Create the invite doc; use a fresh email.                                                |
| Student cannot request/book/pay                             | `accountStatus` suspended/deactivated, or `registrationNo` in profile differs from the typed student number | Activate the account; fix the profile.                                                   |
| Hostel "Book" disabled                                      | Student already has a pending/approved booking                                                              | Admin vacates/rejects it.                                                                |
| "Add your Daraja sandbox keys to MpesaConfig.java first."   | `MpesaConfig.isConfigured()` false                                                                          | Fill [7.2](#72-mpesa-configuration-not-in-the-repo).                                     |
| Payment stays Pending                                       | Customer has not answered, or Daraja is slow                                                                | Wait; reopening Payments resumes polling (≤ 24 h).                                       |
| Prompt refused (code 1001)                                  | A previous prompt is still open                                                                             | Wait ~3 min.                                                                             |
| Offline sign-in says "not enabled on this phone"            | Never signed in online here, 14-day expiry, restored DB without Keystore key                                | Sign in online once.                                                                     |
| Firestore "requires an index"                               | A new compound query                                                                                        | Avoid server `orderBy` on filtered queries (the code sorts in Java) or create the index. |

### 12.3 Diagnostics

- **Logcat tags:** `SyncWorker`, `PaymentTracker`, `DarajaClient`, `OfflineAuthManager`, `SwipeTiming` (temporary diagnostics in `BottomNavHelper`/`SwipeNavigator`, marked for removal).
- **`sync_log` table** (`SyncLog.recent(ctx, n)`): persisted across restarts; no screen displays it yet.
- Passwords and tokens are intentionally never logged.

---

## 13. Build and Deployment

```bash
./gradlew assembleDebug     # debug APK
./gradlew assembleRelease   # release APK (needs signing config, see below)
./gradlew bundleRelease     # AAB for Google Play
```

- The `release` build type exists with `optimization { enable = false }`. **No signing config** is defined: create a keystore and add a `signingConfigs` block (kept out of version control).
- Firebase is the backend; "deploying" it means publishing `firestore.rules` and creating `adminInvites`. There is **no Cloud Functions or custom backend** in the project.
- Before any real distribution: replace sandbox payments, restrict the API key, and finish the items in [14](#14-limitations-improvements-and-roadmap).

---

## 14. Limitations, Improvements and Roadmap

> Everything below the "Current limitations" heading that is phrased as a recommendation is **proposed, not implemented**.

### 14.1 Current limitations

| #   | Finding                                                                                                                                                                                                                                                                                                     | Evidence                                 |
| --- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------- |
| 1   | **Probable rendering bug in `MyRequestsFragment` and `BorrowedBooksFragment`:** each declares `private LinearLayout list;`, which _hides_ the `protected list` set by `ListScreenFragment.onCreateView`. The subclass field is never assigned, so `render()` returns early. Needs confirmation on a device. | Both files                               |
| 2   | Payments are sandbox only; the client decides outcomes.                                                                                                                                                                                                                                                     | `PaymentTracker`, rules                  |
| 3   | `MpesaConfig.java` and several resources (drawables, `data_extraction_rules`, `backup_rules`) are absent from what was supplied.                                                                                                                                                                            | -                                        |
| 4   | Unit registration and registration deadline cannot be created in-app.                                                                                                                                                                                                                                       | rules `write: false`                     |
| 5   | Home bell is a stub toast.                                                                                                                                                                                                                                                                                  | `HomeActivity`                           |
| 6   | `SplashActivity` always shows onboarding when signed out, so `OnboardingPrefs.isCompleted` is currently unused.                                                                                                                                                                                             | `SplashActivity`                         |
| 7   | Admin lists load up to 1000 documents each and compute joins on the phone (`PaymentIndex` reads **all** payments for many screens); `FeeListDialog`/`billMany` silently stops at 450.                                                                                                                       | `AdminRepo`, `PaymentIndex`              |
| 8   | "Registered" is defined slightly differently on the two sides (admin: successful payment; student: profile flag **or** success).                                                                                                                                                                            | `PaymentIndex` vs `PaymentsViewModel`    |
| 9   | `AdminNavHelper`/`AdminSwipeNavigator` duplicate student code (the code says so).                                                                                                                                                                                                                           | -                                        |
| 10  | Dependency alignment: `firebase-auth` pinned in the catalog (`25.0.0`) while other Firebase libs come from BoM `34.17.0`; RecyclerView/ViewPager2 are used but not declared directly; `activity-ktx` in a Java project. Verify versions resolve as intended.                                                | `build.gradle.kts`, `libs.versions.toml` |
| 11  | Accessibility: many screens build views in code with hard-coded sizes/colours, few content descriptions, no dark theme (`Theme.Material3.Light`).                                                                                                                                                           | UI code                                  |
| 12  | UI strings are partly hard-coded (not localisable).                                                                                                                                                                                                                                                         | `HomeActivity`, `HostelData`             |
| 13  | No automated tests in the supplied repository.                                                                                                                                                                                                                                                              | -                                        |
| 14  | Free hostel places are checked at request time and again at approval, but the student list can show a room as bookable that is full by approval time.                                                                                                                                                       | `HostelBaseFragment`, `allocate`         |

### 14.2 Potential improvements

| Priority   | Improvement                                                                                                                                                              | Why / expected benefit                                                                             |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------------- |
| **High**   | Confirm and fix the shadowed `list` field (delete the private `list` in the two fragments).                                                                              | Restores My Requests and Borrowed Books screens.                                                   |
| **High**   | Move payments to a trusted backend (Cloud Functions or a small server holding Daraja secrets, receiving the Safaricom callback, and being the only writer of `success`). | Removes the largest security hole; enables production use.                                         |
| **High**   | Restrict the Firebase API key; enable Firebase App Check.                                                                                                                | Reduces abuse of the project.                                                                      |
| **High**   | Add unit tests for the pure helpers and the payment state machine; run them in CI.                                                                                       | Cheap, high-confidence regression safety.                                                          |
| **Medium** | Replace "read everything then filter on the phone" with Firestore aggregation (`count`, `sum`) or a maintained stats document; add paging (`startAfter`) to admin lists. | Lowers billed reads and memory use as data grows.                                                  |
| **Medium** | Unify the nav/swipe code (`BottomNavHelper` takes a menu + callback; one `SwipeNavigator` with a host interface).                                                        | Removes duplication the code already flags.                                                        |
| **Medium** | Move hard-coded strings to resources; add content descriptions, larger touch targets, dark theme.                                                                        | Accessibility and localisation.                                                                    |
| **Medium** | Add a "Sync status" screen using `SyncLog.recent` and the outbox count.                                                                                                  | Students/admins can see why something has not arrived.                                             |
| **Medium** | Replace `notifyDataSetChanged()` with `DiffUtil`/`ListAdapter`; migrate hand-made `DataChangeNotifier` + SQLite to Room + LiveData/Flow.                                 | Less boilerplate, safer threading. Justified because the code already says Room would do this job. |
| **Low**    | Admin UI for unit registrations and the registration deadline; real in-app notification centre on Home.                                                                  | Completes features whose student half already exists.                                              |
| **Low**    | Push notifications (Firebase Cloud Messaging) for approvals and payment results.                                                                                         | Students learn of decisions without opening the app.                                               |
| **Low**    | Remove `SwipeTiming` diagnostics after the white-screen investigation.                                                                                                   | Cleanliness.                                                                                       |

### 14.3 Proposed features

| Feature                            | Problem solved                              | Components touched                                                  | Prerequisites             |
| ---------------------------------- | ------------------------------------------- | ------------------------------------------------------------------- | ------------------------- |
| Fee receipts as PDF                | Students need proof of payment              | `PaymentActivity`, `TransactionHistoryDialogFragment`, print helper | Backend-verified payments |
| Admin audit log                    | Who approved/changed what                   | `AdminRepo`, new `auditLogs` collection + rules                     | none                      |
| Book return reminders              | Fewer overdue books                         | Cloud Functions/FCM, `loans`                                        | FCM                       |
| Hostel waiting list                | Applying when rooms are full                | `HostelBaseFragment`, `hostelBookings` status                       | rules update              |
| Role claims via custom auth claims | Avoid billed `exists()` reads in every rule | rules, backend admin creation                                       | Cloud Functions           |

### 14.4 Roadmap

```mermaid
flowchart LR
    P1["Phase 1<br/>Fix bugs, secrets hygiene, tests"] --> P2["Phase 2<br/>Trusted payment backend,<br/>App Check, custom claims"]
    P2 --> P3["Phase 3<br/>Refactor: shared nav, Room,<br/>paging, accessibility"]
    P3 --> P4["Phase 4<br/>New features: FCM, receipts,<br/>unit registration admin, audit log"]
    P4 --> P5["Phase 5<br/>Performance, CI/CD, release<br/>signing and store listing"]
```

1. **Phase 1:** fix shadowed `list`; gitignore `MpesaConfig.java`; restrict API key; add unit tests; align dependencies.
2. **Phase 2:** payment backend (depends on 1); App Check; admin custom claims.
3. **Phase 3:** unify navigation helpers; Room migration; paging and server-side aggregates; accessibility/dark theme.
4. **Phase 4:** FCM, receipts, unit registration admin, audit log (depends on 2).
5. **Phase 5:** CI (build + tests), release signing, store listing, monitoring (Crashlytics).

---

## 15. Contributing

```bash
git clone <your-fork-url>
cd MobileScholarSchool
git remote add upstream <original-repo-url>
git checkout -b feature/short-description

# make changes, then:
./gradlew testDebugUnitTest assembleDebug
git add -A
git commit -m "feat: short description"
git push origin feature/short-description
# open a Pull Request against main
```

Guidelines:

- Keep **Java** as the language; follow existing conventions (explanatory comments, small helper classes).
- Database access goes through `DbExecutor` (never the main thread).
- New student writes that must work offline use the **Outbox pattern**; match Firestore rules exactly (same fields, `status = "pending"`, server timestamp).
- Any new Firestore field needs a matching change in `firestore.rules`.
- Never commit `local.properties`, signing keys, `MpesaConfig.java` with real values, or credentials.

---

## 16. License and Acknowledgements

- **License:** none found in the supplied files. _Requires confirmation; add a `LICENSE` file before publishing._
- **Built with:** Android Jetpack (AppCompat, ConstraintLayout, WorkManager, DynamicAnimation, Security-Crypto, ViewPager2, RecyclerView), Material Components, Firebase (Authentication, Cloud Firestore), Safaricom Daraja API.
