# Java backend

This backend uses only the JDK. It serves the frontend and provides a small HTTP API. Records are stored as CSV files under `data/`.

## Run it

Install JDK 17 or later, then:

- Windows: double-click `backend/run.bat`.
- macOS/Linux: run `sh backend/run.sh` from the project folder.

Open <http://localhost:8080>. On first run, the terminal prints a one-time 12-digit admin PIN. Save it privately; the server stores only a salted password hash in `data/`. If you lose it, set an `ADMIN_PIN` environment variable with at least 8 characters before restarting. The server seeds a small sample building on first run; new records are saved in `data/`.

Everyone can view the names of active members. Apartment numbers, phone numbers, balances, outages, payments, and registration are available only after admin login. Five incorrect PIN attempts lock login for 15 minutes. Admin sessions expire after 8 hours.

## API

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/health` | Confirm the Java service is running |
| GET | `/api/active-members` | Public list of active member names only |
| POST | `/api/admin/login` | Admin PIN login; returns a temporary session token |
| GET | `/api/state` | **Admin only:** residents, outages, runs, payments, and totals |
| POST | `/api/residents` | **Admin only:** add a resident (`name`, `unit`, `phone`) |
| POST | `/api/outages` | **Admin only:** record a power cut (`date`, `off`, `back`, `generator`) |
| POST | `/api/runs` | **Admin only:** record a generator run (`date`, `start`, `end`, `litres`, `price`) |
| POST | `/api/payments` | **Admin only:** record a contribution (`residentId`, `date`, `amount`, `method`) |
| POST | `/api/fuel` | **Admin only:** add fuel (`litres`, `price`) |

POST requests use `application/x-www-form-urlencoded`. All admin requests except login require `Authorization: Bearer <session-token>`. The service validates input, calculates shared costs and balances, and saves changes before returning the refreshed state.
