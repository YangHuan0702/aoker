# __APP_NAME__

Fixed platform backend template: Java 21, Spring Boot, JDBC and PostgreSQL. The workflow provisions a database on the platform PostgreSQL instance and writes its non-secret connection settings to `.env.example`. The runtime injects `DATABASE_PASSWORD` from its local or platform secret store.

Run `mvn spring-boot:run`; verify `/api/health` and `/actuator/health`.
