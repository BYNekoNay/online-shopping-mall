# Online Shopping Mall

A full-stack online shopping mall with a hybrid collaborative-filtering recommendation engine. It covers the complete shopping flow (browse / search → cart → multi-shop order splitting → payment → shipping → confirmation → review → refund) for consumers, merchants, and platform administrators, and ships with a reproducible demo seed dataset and offline evaluation script.

## Tech Stack

| Layer | Technology |
| --- | --- |
| Backend | JDK 17, Spring Boot 2.7.18, MyBatis-Plus, Spring Validation, Spring Data Redis, Redisson, JWT (HS256); Knife4j/OpenAPI (optional, disabled by default) |
| Database | MySQL 8.0 (30 tables, including behavior logs, recommendation results and statistics snapshots) |
| Frontend | Vue 3, Vite, Vue Router, Pinia, Element Plus, ECharts, Axios |
| Recommendation | UserCF + ItemCF hybrid collaborative filtering with dynamic α weighting, time decay, per-user max normalization (`score / max`), cold-start popularity fallback and ItemCF similar-product cache |
| Deployment | Docker / Docker Compose, Nginx (static frontend hosting + `/api` reverse proxy) |

## Recommendation Engine

- **Behavior rating matrix**: view 1.0 / favorite 3.0 / purchase 5.0 / positive review 4.0, multiplied by exponential time decay `exp(-0.05 × days)` and normalized per user by max value (`score / max`).
- **UserCF**: inverted-index accumulation of co-interacted items, cosine similarity, Top-K neighbor weighting.
- **ItemCF**: item co-occurrence with cosine similarity, used for similar products and hybrid ranking.
- **Hybrid strategy**: dynamic α (0.6 for highly active users, 0.4 for medium active users) fuses normalized UserCF and ItemCF scores; low-activity users fall back to ItemCF + popularity.
- **Online/offline collaboration**: full recalculation daily at 02:00, incremental recalculation for users active in the last 24 hours at 02:30, and asynchronous per-user refresh after behavior writes.
- **Offline evaluation** (standard library only, no database required):

```bash
python scripts/evaluate_recommend.py                # Top-10 by default
python scripts/evaluate_recommend.py --top-n 20     # Top-20
```

Full benchmark tables and ablation results are in `docs/答辩演示手册.md`.

## Quick Start

### Docker Compose (recommended)

```bash
cp .env.example .env
# Edit .env: set MYSQL_ROOT_PASSWORD, REDIS_PASSWORD and JWT_SECRET (at least 32 random bytes)
docker compose up -d --build
```

Then open `http://localhost`.

### Local Development

1. Start MySQL 8.0 and Redis 7, then import `backend/src/main/resources/sql/V1__init_schema.sql` followed by `backend/scripts/seed-test-data.sql`.
   To regenerate the seed data and images: `python scripts/generate_seed_data.py` and `python scripts/generate_images.py`.
2. Backend:

```bash
cd backend
mvn spring-boot:run -Dspring-boot.run.profiles=dev
# For production use the prod profile and set JWT_SECRET (at least 32 random bytes) and DB_PASSWORD
# run all unit tests with: mvn test
```

3. Frontend:

```bash
cd frontend
npm install
npm run dev
```

## Default Demo Accounts

| Role | Username | Password | Notes |
| --- | --- | --- | --- |
| Administrator | `admin` | `Admin@2026` | Platform admin console |
| Merchant | `merchant_digital` | `Mall@2026` | Digital store (multi-shop order splitting demo) |
| Merchant | `merchant_fashion` / `merchant_food` / `merchant_home` / `merchant_beauty` | `Mall@2026` | Active merchants |
| Pending merchant | `merchant_pending` | `Mall@2026` | Shop application waiting for admin approval |
| Consumer | `user_tech` / `user_beauty` / `user_fashion` / `user_cross` | `Mall@2026` | Users with different interest profiles |
| Cold-start / new user | `user_cold` / `user_new` | `Mall@2026` | Fallback recall paths |
| Regular consumers | `user1`~`user28`, `testuser` | `Mall@2026` | Distributed across five interest clusters |

## Project Structure

```text
online-shopping-mall/
├── backend/      # Spring Boot backend (common / config / security / modules)
├── frontend/     # Vue 3 frontend (multi-stage Dockerfile included)
├── nginx/        # Nginx configuration
├── scripts/      # Seed generation and recommendation evaluation scripts
├── docs/         # Design, audit and defense documentation (Chinese)
├── docker-compose.yml
└── Dockerfile
```

## Documentation

- `README.md` — full Chinese documentation (features, demo accounts, evaluation metrics, deployment)
- `docs/答辩演示手册.md` — defense demo handbook and measured evaluation results