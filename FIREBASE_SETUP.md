# Firebase setup

The web manager and Android app use the same Firebase project, email/password provider, user profiles, Firestore rules, and answer-key paths.

## 1. Firebase project status

- Project: **OMR Suite** (`omr-suite`), on the Spark plan.
- Apps: **OMR Android** (`com.example.orm`) and **OMR Web Manager**.
- Authentication: **Email/Password** is enabled.
- Cloud Firestore: Standard edition, production mode, region `asia-southeast1` (Singapore).
- Firebase Hosting and billing upgrades have not been configured.

The Android SDK dependencies and Google Services Gradle plugin are declared. The downloaded Android config is already at `app/google-services.json`. The web config is in the sibling project at `../ORM-WEB/.env.local`. Both files are intentionally ignored by Git; do not commit them.

These client values identify the Firebase project; access is controlled by Authentication and Firestore Security Rules. Register authorized web domains in Authentication settings before hosting the web app.

## 2. Firestore rules status

The checked-in `firestore.rules` has been published to project `omr-suite` from the Firebase Console. It lets signed-in teachers and admins access records under their assigned school, denies writes to `/users/{uid}`, and denies all unmatched paths. Rule changes can take up to a minute to propagate.

For future changes, from this project directory run `firebase deploy --only firestore:rules,firestore:indexes` after installing and signing in to the Firebase CLI. Review the rules before deploying. The checked-in indexes have not been deployed yet.

## 3. Provision school and teacher membership

In the Firebase console, create `schools/{schoolId}` with a display `name`. For every teacher, create `users/{firebaseAuthUid}` with:

```json
{
  "schoolId": "schoolId",
  "role": "teacher",
  "displayName": "Tên giáo viên"
}
```

Teachers can create an Email/Password account from the login screen in either app. The new account remains signed in on a waiting screen and cannot access school data until an administrator creates `users/{firebaseAuthUid}` with the fields above. Use `role: "admin"` for an administrator. Membership documents must be provisioned by a trusted administrator; neither client app can create or change them. The Firebase Authentication console shows the new account's UID.

No app user accounts, school records, or membership profiles have been created yet. Until an account has a matching `users/{uid}` profile with `schoolId` and role, it can authenticate but cannot read or manage school data. After creating the profile, the teacher can tap **Kiểm tra quyền truy cập** or sign in again.

## 4. Shared Firestore structure

```text
users/{uid}
schools/{schoolId}
  academicYears/{yearId}
    grades/{gradeId}
      classes/{classId}
        subjects/{subjectId}
          exams/{examId}
            answerKeys/{codeOrCodeAndTrack}
```

Each answer document stores the existing `schema_version: 1` answer-key fields plus the school, year, grade, class, and exam IDs, revision, and update information. The answer code is a string, so a code such as `0123` keeps its leading zero. For Tin học, separate documents are used for each `track`.

## 5. Run the web manager

The React web app is a separate sibling project in `../ORM-WEB/`. From the Android project directory:

```powershell
cd ..\ORM-WEB
Copy-Item .env.example .env.local
npm install
npm run dev
```

Users sign in or create an account with Firebase email/password. School administrators provision membership documents before the new account can access school data.
