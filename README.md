# PowerCut — Shared Generator Manager

An apartment-building app for recording power cuts, generator use, fuel, shared costs, and resident payments.

## Run with the Java backend

Install JDK 17 or later. From this project folder:

- On Windows, double-click `backend/run.bat`.
- On macOS or Linux, run `sh backend/run.sh`.

Then open <http://localhost:8080>. The Java server also serves the frontend, so the app uses the Java API automatically. On first run the terminal prints an admin PIN; save it privately. Everyone can view active member names, while only the admin can open the dashboard or register residents. Records and a salted PIN hash are stored in the local `data/` folder. Keep the server terminal open while using the app.

## Hosted app

The hosted app uses a server-side Worker and shared D1 database. Everyone can see active member names; admin login protects registration and private building records. The hosted admin PIN and signing key are configured as runtime secrets, never stored in browser code. The local Java backend remains available for running the project with JDK 17 or later.

See [backend/README.md](backend/README.md) for the API routes and data details.
