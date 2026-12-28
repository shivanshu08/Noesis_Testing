# NOESIS Manager

> **Enterprise-grade test automation management platform** for orchestrating, executing, and monitoring System Testing (ST) automation scripts — built for QA teams that demand visibility, control, and speed.

---

## 📖 Table of Contents

- [Overview](#overview)
- [Key Features](#key-features)
- [Architecture](#architecture)
- [Tech Stack](#tech-stack)
- [Prerequisites](#prerequisites)
- [Getting Started](#getting-started)
- [Project Structure](#project-structure)
- [Application Modules](#application-modules)
- [API Reference](#api-reference)
- [Security](#security)
- [Contributing](#contributing)
- [License](#license)

---

## Overview

**NOESIS Manager** is a full-stack web application designed to centralize and streamline the management of automated system tests. It provides a unified interface for browsing test scripts, organizing them into reusable test suites, triggering executions (on-demand or scheduled), and reviewing results — all with real-time feedback through live log streaming.

The platform bridges the gap between test automation frameworks (Playwright YAML) and QA teams by providing an intuitive web dashboard that surfaces execution trends, failure analysis, and notification-based alerting.

---

## Key Features

### 📊 Dashboard & Analytics
- **Execution overview** with total runs, pass/fail rates, and script counts
- **Execution Trend Graph** — 30-day rolling timeline of test results
- **Failure Analysis Heatmap** — visual hot-spots for frequently failing scripts
- **Last Run Summary** — quick-glance status of the most recent execution

### 📝 Script Management
- Browse, search, and filter all registered ST automation scripts
- Organize scripts by **categories** (Configuration, Feature, Manual, Sanity, API, etc.)
- Enable/disable individual scripts
- **Sync from source** — discover and register YAML scenarios from the configured Playwright checkout
- Tag-based metadata for flexible organization

### 🧩 Test Suites
- Create custom groupings of scripts for batch execution
- Organize scenarios into reusable execution order
- Suite-level metadata and descriptions
- Reusable across scheduled and on-demand runs

### ▶️ Execution Engine
- **On-demand execution** — select scripts or suites and run instantly
- **Scheduled execution** — cron-based recurring runs and one-time scheduled runs via date picker
- **Live log updates** — execution output is polled from the Java API while a run is active
- **Parallel scripts** — one run can use several browsers at the same time, each script in its own browser
- **Live Board** — watch every browser side by side; pause one script, edit its YAML or JSON, and continue from the same step
- **Result email** — choose per run or schedule who gets the result, and whether on pass, on failure, always or never
- **Run queue** — one run is active at a time, and later runs wait their turn and start by themselves
- **Stop or cancel** — end the active run, or remove a waiting run from the queue
- Playwright scenario execution with live step checkpoints

### 📜 History & Reporting
- Paginated execution history with status-based filtering
- **Run Detail View** — per-script pass/fail breakdown with full log output
- **CSV Export** — download execution history as spreadsheets
- **Reports in the database** — each report file of a run is stored in PostgreSQL as well as on disk, so it survives a lost or moved reports folder
- **PDF Reports** — generate detailed per-run reports with jsPDF

### 🔔 Notifications
- Real-time toast notifications for execution completions
- Persistent notification center with read/unread tracking
- Database-backed notification history with polling sync
- Severity-based categorization (success, warning, error)
- Alerts for finished runs, skipped schedules and access requests, each linking to the page concerned

### 📋 Application Logs
- Centralized logging of all API requests, system events, and audit trails
- Filterable by date, severity, module, and action
- Request audit middleware for complete HTTP lifecycle tracking

### 🎨 Theming & UX
- **Light/Dark mode** with seamless toggle and persistent preference
- Premium UI with PrimeNG Aura theme
- Responsive sidebar navigation with collapsible mode
- Profile management with avatar upload
- Keyboard shortcuts (Ctrl+K command palette)
- Session timeout detection with themed alert banners

### 👥 User Management
- Role-based access control (**Admin**, **Tester**, **Viewer**)
- Admins: full platform access including user management
- Testers: script execution and suite creation
- Viewers: read-only dashboard and history access
- Per-application roles: the role a user holds in Test Automation decides what they can do there, while the account role decides who manages users and the platform
- Profile settings with password change capability

---

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                     Frontend (Angular 21)                    │
│  ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌───────────────┐  │
│  │Dashboard │ │ Scripts  │ │  Runner  │ │   History     │  │
│  └────┬─────┘ └────┬─────┘ └────┬─────┘ └──────┬────────┘  │
│       │             │            │               │           │
│       └─────────────┴────────────┴───────────────┘           │
│                          │  HTTP + polling                 │
└──────────────────────────┼───────────────────────────────────┘
                           │
┌──────────────────────────┼───────────────────────────────────┐
│                     Backend (Plain Java 17 HTTP Server)      │
│  ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌───────────────┐  │
│  │ Auth API │ │Script API│ │Exec API  │ │ Scheduler     │  │
│  │  (JWT)   │ │          │ │+Polling  │ │   (Java)      │  │
│  └────┬─────┘ └────┬─────┘ └────┬─────┘ └──────┬────────┘  │
│       │             │            │               │           │
│       └─────────────┴────────────┴───────────────┘           │
│                          │                                   │
│  ┌───────────────────────┼────────────────────────────────┐  │
│  │              PostgreSQL Database                       │  │
│  │  Users │ Scripts │ Suites │ Runs │ Results │ Logs      │  │
│  └────────────────────────────────────────────────────────┘  │
│                          │                                   │
│  ┌───────────────────────┼────────────────────────────────┐  │
│  │          Test Execution Engine (Playwright YAML)        │  │
│  └────────────────────────────────────────────────────────┘  │
└──────────────────────────────────────────────────────────────┘
```

---

## Tech Stack

| Layer         | Technology                                           |
|:--------------|:-----------------------------------------------------|
| **Frontend**  | Angular 21, PrimeNG (Aura theme), Chart.js, SCSS     |
| **Backend**   | Java 17, JDK HttpServer, JDBC                        |
| **Database**  | PostgreSQL 14+                                       |
| **Auth**      | JWT (JSON Web Tokens), bcrypt password hashing       |
| **Execution** | Node.js and the Noesis Playwright YAML runner                |
| **Scheduler** | Java-backed scheduled run persistence                 |
| **Logging**   | Plain Java logging, centralized app_logs table        |
| **Security**  | CORS, JWT, role-based access control                  |
| **Reporting** | jsPDF, jspdf-autotable, CSV export                   |
| **Live updates** | REST polling while executions are running         |

---

## Prerequisites

Before setting up the project, ensure the following software is installed:

| Software          | Version    | Purpose                            |
|:------------------|:-----------|:-----------------------------------|
| **Node.js**       | 18+        | Angular tooling and Playwright execution              |
| **npm**           | 10+        | Package management                 |
| **PostgreSQL**    | 14+        | Primary database                   |
| **Angular CLI**   | 21+        | Frontend build & serve             |
| **Java JDK**      | 17         | Backend runtime |
| **Apache Maven**  | 3.8+       | Backend build tool            |

---

## Getting Started

### 1. Clone the Repository

```bash
git clone <repository-url>
cd Noesis_Testing
```

### 2. Database Setup

Create a PostgreSQL database and apply the schema:

```bash
psql -U <your_db_user> -f database/schema.sql
```

This will create all required tables, indexes, triggers, enum types, and seed data including default script categories and sample test suites.

### 3. Backend Setup

```bash
cd backend
mvn -v
```

Create a `.env` file based on the provided `.env.example` template. Update all placeholder values with your actual configuration:

```bash
cp .env.example .env
# Edit .env with your database credentials and configuration
```

Initialize the database (creates initial admin user if not already present):

```bash
mvn -Dexec.mainClass=com.noesis.NoesisTestingApplication exec:java
```

Start the development server:

```bash
npm run dev
```

The API server will start and display the configured port in the console.

### 4. Frontend Setup

```bash
cd frontend
npm install
ng serve
```

The Angular development server will be available at `http://localhost:4200` by default.

---

## Project Structure

```
Noesis_Testing/
│
├── database/
│   └── schema.sql                  # PostgreSQL schema, enums, triggers & seed data
│
├── backend/
│   ├── src/main/java/com/noesis/
│   │   ├── config/                 # CORS and .env bootstrap
│   │   ├── NoesisTestingApplication.java # Plain Java API server
│   │   ├── db/                     # JDBC helpers
│   │   ├── security/               # JWT auth interceptor
│   │   ├── service/                # Schema and execution services
│   │   └── web/                    # API helpers and exception handling
│   ├── src/main/resources/
│   │   └── noesis.properties       # Plain Java backend marker
│   ├── .env.example                # Environment variable template
│   ├── pom.xml                     # Java dependencies & build
│   └── package.json                # Optional Maven command aliases
│
├── frontend/
│   └── src/app/
│       ├── components/             # Shared/reusable UI components
│       ├── guards/                 # Route guards (auth, guest, admin, edit)
│       ├── interceptors/           # HTTP interceptors (JWT token injection)
│       ├── layout/
│       │   └── main-layout/        # Sidebar navigation, profile, theme toggle
│       ├── models/                 # TypeScript interfaces & types
│       ├── pages/
│       │   ├── login/              # Authentication & user management screens
│       │   ├── dashboard/          # Analytics dashboard with charts & widgets
│       │   ├── scripts/            # Script browsing, filtering & management
│       │   ├── runner/             # Script/suite execution with live logs
│       │   ├── suites/             # Test suite creation & management
│       │   ├── history/            # Execution history with export options
│       │   ├── run-detail/         # Per-run detailed results & logs
│       │   ├── logs/               # Application log viewer
│       │   └── notifications/      # Notification center
│       ├── services/
│       │   ├── auth.service.ts     # Authentication state & API
│       │   ├── script.service.ts   # Script data API
│       │   ├── execution.service.ts# Execution API & polling client
│       │   ├── suite.service.ts    # Test suite API
│       │   ├── log.service.ts      # Application log API
│       │   ├── theme.service.ts    # Dark/light mode management
│       │   ├── session.service.ts  # Session timeout detection
│       │   ├── notification.service.ts      # Notification state & API
│       │   └── notification-toast.service.ts# Toast notification helper
│       ├── app.routes.ts           # Application routing configuration
│       ├── app.config.ts           # Angular providers & configuration
│       └── app.scss                # Global styles & theme variables
│
├── .gitignore
└── README.md
```

---

## Application Modules

### Authentication & Authorization
- JWT-based stateless authentication
- Password hashing with bcrypt
- Role-based route protection via Angular guards (`authGuard`, `adminGuard`, `editGuard`, `guestGuard`)
- Session timeout detection with automatic redirect
- Profile management (name, email, avatar upload with client-side compression)

### Playwright script workflow

The Test Automation workspace reads the checked-out branch of the [Noesis Playwright repository](https://github.com/prashantguleria/noesis-automation-playwright). Set `PLAYWRIGHT_AUTOMATION_PATH` in `backend/.env`. The Windows default is `D:/noesis-automation-playwright`. Prepare that checkout with `npm ci`, `npm run build`, and `npx playwright install chromium`. If you use a custom browser installation, set `PLAYWRIGHT_BROWSERS_PATH` to its browser cache when launching Manager.

1. Open **Test Automation** from the Manager launcher and sign in. For an empty database, set `NOESIS_MASTER_PASSWORD` locally before backend startup. Startup provisions `shivanshu_dev` as administrator. Existing accounts are managed in **User Management**.
2. Open **Scripts** and sync the catalog after switching branches or adding files. The catalog discovers YAML scenarios and reusable flows. Java script rows remain available to historical runs.
3. Open **Runner**, select scenarios or a saved suite, and choose a ready target, mode and browser options. Suites run scenarios in dependency order and track individual outcomes. **Browsers at the same time** lets independent scenarios run in parallel.
4. During a supported post-execution run, open **Live Board**, choose **Pause to edit** on a script and wait for its next step. Correct the pending or later steps in the YAML, or values in its JSON data, and choose **Save and continue**. The script goes on in the same browser session. Setup and completed steps must remain intact.
5. Use **Execution History** to review logs, per-scenario outcomes and the runner's reports. Workspace changes are saved to the local automation checkout.
### Playwright suites

Use **Test Suites** to group scenarios, move them up or down in the saved sequence, and review which suites are ready. The Runner expands configured prerequisites before their dependents. Runs launched from an unchanged suite are linked to its **Last Run** status and detail.

To install the starter suites, first sync the Playwright catalog and configure the PostgreSQL connection with normal PG* settings or a PostgreSQL password prompt. Run from the repository root using PowerShell 7:

```powershell
./database/seed-playwright-suites.ps1 -AutomationRoot D:/noesis-automation-playwright
```

The script uses the checkout’s run plans to build ordered sign-in smoke, Passport access, Configuration regression, Intake regression, manual Intake, and Intake review suites. Existing suites with matching names are kept unless `-Replace` is passed. Take a database backup before using `-Replace`, which deletes saved suites and their linked inactive schedules. The script checks catalog coverage before making changes and refuses replacement while suite schedules are active.

### Scheduling System
- **Recurring runs** — define cron expressions for automated periodic execution
- **One-time runs** — schedule a specific date/time for a single execution
- Managed by the Java backend with database persistence for state tracking
- A due schedule joins the run queue. If it cannot start, for example because the target is unreachable, that occurrence is skipped, its owner is notified, and the schedule stays active
- A schedule is skipped while its previous run is still waiting or running
- Only the person who created a schedule, or an administrator, can pause or delete it

### Parallel scripts
One run is active at a time and may use several browsers. `EXECUTION_MAX_PARALLEL` is the upper limit (4 by default) and each run chooses its own number, starting at 1. A script waits until its dependencies have finished. Run scripts in parallel only when they do not sign in as the same single-session user or change the same data.

### Editing a paused script
- The YAML can change from the pending step onwards. Steps that already ran are locked.
- Changed JSON values are replaced in the memory of the running browser. If a value cannot be found there, the script stays paused and the Live Board offers to continue with the data that is already loaded.
- A JSON file that another running script uses can be edited once that script is paused too.

### Stored reports
Report files are saved in `execution_artifact_contents`, one row per file, linked to `execution_artifacts`. Deleting a run deletes its files. The copy on disk is kept. Files larger than `REPORT_DB_MAX_MB` (50 by default) stay on disk only. At startup, reports of earlier runs that are still on disk are copied into the database in the background.

### Result email
The run and schedule dialogs choose when the result is mailed (always, only on failure, only on pass, never), to whom (up to 25 addresses, users or not), and whether the report of each script is attached. This needs `MAIL_ENABLED=true` and the SMTP settings. Runs without a choice, such as older schedules, are mailed to all active administrators and testers.

### Run queue
Runs that are started while another is active wait in order. `EXECUTION_QUEUE_LIMIT` sets how many may wait (20 by default). The queue is held in memory, so a backend restart ends waiting runs and notifies the people who started them.

### Backend tests
Run `mvn test` in `backend`. The API tests need a dedicated PostgreSQL database whose name ends in `_test`, and Node.js. They are skipped unless `NOESIS_TEST_DB` is set. **All tables in that database are dropped first.**

```powershell
$env:NOESIS_TEST_DB = "noesis_test"   # DB_HOST, DB_PORT, DB_USER and DB_PASSWORD apply too
mvn test
```

---

## API Reference

### Authentication
| Method | Endpoint                  | Description               | Access   |
|:-------|:--------------------------|:--------------------------|:---------|
| POST   | `/api/auth/login`         | User login                | Public   |
| POST   | `/api/auth/register`      | User registration         | Public   |
| GET    | `/api/auth/me`            | Get current user profile  | Auth     |
| PUT    | `/api/auth/profile`       | Update user profile       | Auth     |
| PUT    | `/api/auth/change-password`| Change password          | Auth     |

### Scripts
| Method | Endpoint                  | Description               | Access   |
|:-------|:--------------------------|:--------------------------|:---------|
| GET    | `/api/scripts`            | List scripts (filterable) | Auth     |
| GET    | `/api/scripts/categories` | List script categories    | Auth     |
| POST   | `/api/scripts/sync`       | Sync scripts from source  | Admin    |

### Execution
| Method | Endpoint                   | Description                  | Access   |
|:-------|:---------------------------|:-----------------------------|:---------|
| POST   | `/api/execution/run`       | Execute selected scripts     | Tester+  |
| POST   | `/api/execution/stop/:id`  | Stop a running execution     | Tester+  |
| POST   | `/api/execution/pause/:id`, `/resume/:id` | Pause or continue the run, or one script with `{"scriptId"}` | Tester+  |
| GET    | `/api/execution/options`   | Browser limit and mail recipients for the dialogs | Tester+  |
| GET    | `/api/execution/runs`      | Execution history (paginated)| Auth     |
| GET    | `/api/execution/stats`     | Dashboard statistics         | Auth     |

### Test Suites
| Method | Endpoint                  | Description               | Access   |
|:-------|:--------------------------|:--------------------------|:---------|
| GET    | `/api/suites`             | List all test suites      | Auth     |
| POST   | `/api/suites`             | Create a new test suite   | Tester+  |

### Notifications
| Method | Endpoint                       | Description               | Access |
|:-------|:-------------------------------|:--------------------------|:-------|
| GET    | `/api/notifications`           | List user notifications   | Auth   |
| PUT    | `/api/notifications/:id/read`  | Mark as read              | Auth   |
| DELETE | `/api/notifications`           | Clear all notifications   | Auth   |

### System
| Method | Endpoint                  | Description               | Access   |
|:-------|:--------------------------|:--------------------------|:---------|
| GET    | `/api/logs`               | Query application logs    | Auth     |
| GET    | `/api/users`              | List all users            | Admin    |

---

## Security

The platform implements multiple layers of security:

- **Authentication** — Stateless JWT tokens with configurable expiration
- **Password Security** — bcrypt hashing with salt rounds
- **Rate Limiting** — General API rate limiting (500 requests/15 min) and stricter auth endpoint limiting (20 requests/15 min)
- **HTTP/API Security** — CORS, JWT validation, and role checks in plain Java
- **CORS** — Configurable origin allowlist
- **Role-Based Access** — Three-tier permission model (Admin > Tester > Viewer)
- **Request Auditing** — Full HTTP lifecycle logging for compliance and debugging
- **Input Validation** — Payload size limits and parameter sanitization

---

## Environment Configuration

The backend is configured via `backend/.env` (copy from `backend/.env.example`). Common settings:

| Feature                     | Env var(s)                                                                 | Example value (default)                                           |
|:----------------------------|:---------------------------------------------------------------------------|:------------------------------------------------------------------|
| **Backend port**            | `PORT`                                                                     | `3000`                                                            |
| **Postgres host/port**      | `DB_HOST`, `DB_PORT`                                                       | `localhost`, `5432`                                               |
| **Postgres credentials**    | `DB_USER`, `DB_PASSWORD`                                                   | `postgres`, `your_postgres_password`                              |
| **Postgres database**       | `DB_NAME`                                                                  | `noesis_testing`                                                  |
| **DB pool size**            | `DB_CONNECTION_LIMIT`                                                      | `10`                                                              |
| **JWT secret**              | `JWT_SECRET`                                                               | `noesis-testing-jwt-secret-change-in-production`                  |
| **JWT expiry**              | `JWT_EXPIRES_IN`                                                           | `24h`                                                             |
| **Automation checkout** | `PLAYWRIGHT_AUTOMATION_PATH` | `D:/noesis-automation-playwright` |
| **Reports output** | `PLAYWRIGHT_REPORTS_PATH` | `.noesis-playwright-reports` |
| **Browsers per run** | `EXECUTION_MAX_PARALLEL` | `4` |
| **Largest report kept in the database** | `REPORT_DB_MAX_MB` | `50` |
| **Initial administrator password** | `NOESIS_MASTER_PASSWORD` | Set locally for an empty database |
| **Frontend origin (CORS)**  | `CORS_ORIGIN`                                                              | `http://localhost:4200`                                           |

**Backend base URL:** `http://localhost:<PORT>` (default: `http://localhost:3000`)

**Script runner URL (UI):** `http://localhost:4200/runner`

**Script execution URL (API):** `POST http://localhost:<PORT>/api/execution/run`

> ⚠️ **Important**: Never commit the `.env` file to version control. It is already included in `.gitignore`.

---

## Scripts

### Backend

| Command          | Description                              |
|:-----------------|:-----------------------------------------|
| `mvn -Dexec.mainClass=com.noesis.NoesisTestingApplication exec:java` | Start the Java backend on the configured port |
| `mvn -DskipTests package` | Build the Java backend jar             |
| `npm run dev`    | Alias for the Maven exec Java command     |
| `npm run build`  | Alias for `mvn -DskipTests package`       |
| `npm start`      | Run the packaged Java jar                 |

### Frontend

| Command          | Description                              |
|:-----------------|:-----------------------------------------|
| `ng serve`       | Start Angular dev server                 |
| `ng build`       | Build production bundle                  |
| `ng test`        | Run unit tests                           |

---

## Contributing

1. Fork the repository
2. Create a feature branch (`git checkout -b feature/your-feature`)
3. Commit your changes (`git commit -m 'Add your feature'`)
4. Push to the branch (`git push origin feature/your-feature`)
5. Open a Pull Request

Please ensure all code follows the existing patterns and conventions established in the codebase.

---

## License

This project is proprietary software developed by **Drogevate Solutions Private Limited**. All rights reserved.
