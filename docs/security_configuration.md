# ��а� ���� �� ���� Ȯ��

- ���� ������ Git���� ���ܵǴ� .env �Ǵ� ȯ�溯���� DB_USERNAME, DB_PASSWORD, JWT_SECRET_KEY, AWS_ACCESS_KEY, AWS_SECRET_KEY, TOSS_CLIENT_KEY, TOSS_SECRET_KEY �� �ʿ��� ������ �����Ѵ�. ��а��� ���� ��ü�� �������丮�� �������� �ʴ´�.
- JWT_SECRET_KEY�� ������ ������ ������ 32����Ʈ �̻��� ���� Base64 �������� ���ڵ��� ȯ�溯���� �����Ѵ�. �����ǰų� ����� ���� Ű�� ���� ����� ����ߴٸ� ��ü�ϰ� ���� ��ū�� ����Ѵ�.
- � ������ GitHub Actions�� ���� ���࿡�� main�� confirm_deployment�� �����ؾ� ����ȴ�. �̷� ���ۼ��̳� �Ϲ� push�� AWS�� �������� �ʴ´�.
- ������ �ʿ��� GitHub Secrets: EC2_HOST, EC2_USER, EC2_SSH_KEY, MYSQL_ROOT_PASSWORD, DB_USERNAME, DB_PASSWORD, JWT_SECRET_KEY, GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET, GOOGLE_EMAIL, GOOGLE_APP_PASSWORD, AWS_REGION, ECR_REGISTRY, ECR_REPOSITORY, AWS_ACCESS_KEY, AWS_SECRET_KEY, AWS_S3_BUCKET, TOSS_CLIENT_KEY, TOSS_SECRET_KEY. DB ������ root�� �ƴ� ���� �������� �����ϰ� root�� �� ��й�ȣ�� �и��Ѵ�.
- ���� MySQL/Redis �����̳ʸ� �ڵ����� �������� �ʴ´�. ���� �����Ϳ� DB ����� ������ ���, ���� ���� ���� �� ����� ���� ���� �� �����ؾ� �Ѵ�. �ű� DB�� named volume�� ���� ��Ʈ��ũ�� ����Ѵ�. ���� �����̳��� ��Ʈ ���� ���δ� ���� Ȯ���Ѵ�.
- Grafana�� GRAFANA_ADMIN_PASSWORD�� ȯ�濡�� �Է��Ѵ�. ���� Grafana DB�� �̹� ������ ������ ������ ���� ��й�ȣ�� ���� ȸ���ؾ� �Ѵ�.
- ���� ������ GitHub Actions���� �Ź� ������ �ݸ� MySQL �ӽ� ��й�ȣ�� ���� MySQL Ʈ������� ����Ѵ�. ���� � ��а��̳� ������ Ű�� �ʿ����� ������ � ���񽺴� �������� �ʴ´�.
- ����: python3 scripts/check-security-config.py �� ���� ���� ���� ��ũ�÷�.
