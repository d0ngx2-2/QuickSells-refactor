"""Fail the build for fixed credentials in the supported committed configs."""
from pathlib import Path
import re

root = Path(__file__).resolve().parents[1]
def read(p):
    return (root / p).read_text(encoding="utf-8")

fields = ("JWT_SECRET_KEY", "DB_PASSWORD", "AWS_ACCESS_KEY", "AWS_SECRET_KEY",
          "TOSS_SECRET_KEY", "GOOGLE_CLIENT_SECRET", "GOOGLE_APP_PASSWORD")
for profile in ("local", "prod"):
    config = read(f"src/main/resources/application-{profile}.yml")
    for field in fields:
        assert not re.search(r"\$\{" + field + r":[^}]*\}", config), f"Secret fallback: {profile}/{field}"
    assert "${JWT_SECRET_KEY}" in config, f"JWT env required: {profile}"
deploy = read(".github/workflows/deploy.yml")
assert "workflow_dispatch:" in deploy and "confirm_deployment" in deploy, "Manual deployment confirmation required"
assert not re.search(r"(?m)^\s*push:", deploy), "Do not auto-deploy"
assert "$" + "{{ secrets.MYSQL_ROOT_PASSWORD }}" in deploy
assert "$" + "{{ secrets.DB_PASSWORD }}" in deploy
assert "docker rm -f quicksells-mysql" not in deploy, "Keep database data containers"
assert "GF_SECURITY_ADMIN_PASSWORD=${GRAFANA_ADMIN_PASSWORD:?" in read("monitoring/docker-compose.yml")
ignore = read(".gitignore").splitlines()
assert all(rule in ignore for rule in (".env", ".env.*", "!.env.example", "*.pem", "*.key")), "Missing secret ignore rules"
validation = root / ".github/workflows/payment-validation.yml"
if validation.exists():
    workflow = validation.read_text(encoding="utf-8")
    assert "openssl rand -hex 32" in workflow and "QUICKSELLS_RESUME_DB_PASSWORD" in workflow
    test = read("src/resumeTest/java/com/example/quicksells/domain/payment/validation/PaymentConcurrencyValidationTest.java")
    assert 'System.getenv("QUICKSELLS_RESUME_DB_PASSWORD")' in test
    assert not re.search(r'config\.setPassword\("\w+"\)', test), "Fixed payment test DB password"
for path in ("src/test/java/com/example/quicksells/domain/auth/service/AuthServiceTest.java",
             "src/test/java/com/example/quicksells/domain/user/service/UserServiceTest.java"):
    assert not re.search(r"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", read(path)), f"JWT literal: {path}"
print("SECURITY_CONFIG_CHECK PASS")
