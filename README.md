# Panned Out

Panned Out is a meal planning app designed to make an everyday task of meal planning easy. It centralizes meal organization, recipes, nutrition information, and even the mundaneness of creating a shopping list

## Tech Stack

### Frontend
- React
- Vite
- Javascript
- CSS

### Backend
- Java

## Deploy on Render with Neon PostgreSQL

The root Dockerfile builds the React site and Java API into one service.
The included `render.yaml` uses a free Render web service and requires
PostgreSQL at startup. Create the Neon project on the Free plan, then use the
**Blueprint** flow in Render to connect the GitHub branch containing these files.
Enter the following values in Render using the project's connection details
from the Neon **Connect** dialog.

- `PANNED_OUT_JDBC_URL` uses the format
  `jdbc:postgresql://<neon-host>/<database>`. Use the host and database from
  Neon and leave the credentials out of this value. The driver verifies TLS
  certificates and the server hostname by default.
- `PANNED_OUT_DB_USER` is the Neon database role. It needs permission to
  create the app's table in the database schema on first startup.
- `PANNED_OUT_DB_PASSWORD` is that role's password. Enter it in Render's
  dashboard and keep it out of Git.

Accounts, recipes, calendar entries, and saved shopping lists are persisted in
PostgreSQL, along with account profiles and settings. The `panned_out_documents` table stores the existing repository
documents keyed by account and document path. A fresh database starts empty.
Existing local files require a separate import. Sessions are held in memory,
so users sign in again after the service restarts or wakes up.

Enable AI photo recipes with `GEMINI_API_KEY` and the kitchen assistant with
`GROQ_API_KEY`. Add both values in the Render service's **Environment** tab.
The rest of the site can start while those provider keys are being configured.

See [Render Blueprints](https://render.com/docs/infrastructure-as-code) and
[Connect Java to Neon](https://neon.com/docs/guides/java).

The same container can also run with local file storage when PostgreSQL is
unconfigured and optional. For that mode, run one instance behind HTTPS,
route traffic to the container's `PORT` (8080 by default), and mount a
persistent volume at `/app/data`, writable by UID and GID `10001`.

## Current Sprint - Sprint 1

- Login UI
- Calendar Home Page
- Meal Cards
- Recipe Information

## Future Planned Features

- Meal plan selections
- Nutrition Information
- Recipe difficulty organization
- AI meal photo recognition and recipe generation
- Nutrition estimations
- Generated shopping lists

