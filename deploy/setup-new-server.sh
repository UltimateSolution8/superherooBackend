#!/usr/bin/env bash
#
# Superherooo Full Server Setup & Deployment Script
# Target: Ubuntu 24.04 LTS (x86_64)
#
set -euo pipefail

TARGET_HOST="${1:-root@157.245.101.57}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
HELP_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
SECRETS_DIR="$HOME/.config/superherooo-deploy-staged"

echo "=========================================================="
echo " Superherooo Production Server Provisioning"
echo " Target: $TARGET_HOST"
echo "=========================================================="

echo "==> Step 1: Installing Node.js 22 LTS on server"
ssh "$TARGET_HOST" 'bash -s' << 'REMOTE_NODE'
set -euo pipefail
if ! command -v node >/dev/null 2>&1; then
    curl -fsSL https://deb.nodesource.com/setup_22.x | bash -
    apt-get install -y nodejs
fi
node -v
npm -v
REMOTE_NODE

echo "==> Step 2: Creating system users and directories"
ssh "$TARGET_HOST" 'bash -s' << 'REMOTE_USERS'
set -euo pipefail

id superheroo >/dev/null 2>&1 || useradd --system --home /opt/superheroo --shell /usr/sbin/nologin superheroo
id livekit >/dev/null 2>&1 || useradd --system --home /var/lib/livekit --shell /usr/sbin/nologin livekit

install -d -o superheroo -g superheroo -m 750 /opt/superheroo /opt/superheroo/releases /var/log/superheroo
install -d -o superheroo -g superheroo -m 750 /opt/superheroo-realtime /opt/superheroo-realtime/releases
install -d -o livekit -g livekit -m 750 /var/lib/livekit
install -d -o root -g livekit -m 750 /etc/livekit /etc/livekit/certs
install -d -o root -g superheroo -m 750 /etc/superheroo
install -d -o root -g root -m 755 /var/www/superheroo-admin /var/www/superheroo-admin/releases /var/www/html/.well-known/acme-challenge
REMOTE_USERS

echo "==> Step 3: Deploying configuration files & secrets"
scp -p "$SECRETS_DIR/api.env" "$TARGET_HOST:/etc/superheroo/api.env"
scp -p "$SECRETS_DIR/realtime.env" "$TARGET_HOST:/etc/superheroo/realtime.env"
scp -p "$SECRETS_DIR/livekit.yaml" "$TARGET_HOST:/etc/livekit/livekit.yaml"
scp -p "$SECRETS_DIR/firebase-service-account.json" "$TARGET_HOST:/opt/superheroo/firebase-service-account.json"
scp -p "$SECRETS_DIR/livekit-server" "$TARGET_HOST:/usr/local/bin/livekit-server"

ssh "$TARGET_HOST" 'bash -s' << 'REMOTE_PERMS'
set -euo pipefail
chown root:superheroo /etc/superheroo/api.env /etc/superheroo/realtime.env
chmod 0640 /etc/superheroo/api.env /etc/superheroo/realtime.env
chown root:livekit /etc/livekit/livekit.yaml
chmod 0640 /etc/livekit/livekit.yaml
chown superheroo:superheroo /opt/superheroo/firebase-service-account.json
chmod 0640 /opt/superheroo/firebase-service-account.json
chmod 0755 /usr/local/bin/livekit-server
REMOTE_PERMS

echo "==> Step 4: Deploying Application Artifacts"
# 4a. Spring Boot Backend
echo "    -> Uploading Backend JAR..."
JAR="$HELP_ROOT/Backend/target/api-0.1.0.jar"
[ -f "$JAR" ] || (cd "$HELP_ROOT/Backend" && mvn -DskipTests package)
RELEASE_ID="$(date +%Y%m%d%H%M%S)"
ssh "$TARGET_HOST" "mkdir -p /opt/superheroo/releases/$RELEASE_ID"
rsync -avz "$JAR" "$TARGET_HOST:/opt/superheroo/releases/$RELEASE_ID/app.jar"
ssh "$TARGET_HOST" "ln -sfn /opt/superheroo/releases/$RELEASE_ID/app.jar /opt/superheroo/app.jar && chown -R superheroo:superheroo /opt/superheroo"

# 4b. Realtime Gateway
echo "    -> Uploading Realtime Node service..."
ssh "$TARGET_HOST" "mkdir -p /opt/superheroo-realtime/releases/$RELEASE_ID"
rsync -avz --exclude 'node_modules' "$HELP_ROOT/Realtime/" "$TARGET_HOST:/opt/superheroo-realtime/releases/$RELEASE_ID/"
ssh "$TARGET_HOST" "cd /opt/superheroo-realtime/releases/$RELEASE_ID && npm ci --omit=dev && ln -sfn /opt/superheroo-realtime/releases/$RELEASE_ID /opt/superheroo-realtime/current && chown -R superheroo:superheroo /opt/superheroo-realtime"

# 4c. Admin Portal
echo "    -> Uploading Admin Portal static files..."
ssh "$TARGET_HOST" "mkdir -p /var/www/superheroo-admin/releases/$RELEASE_ID"
rsync -avz "$HELP_ROOT/Admin/dist/" "$TARGET_HOST:/var/www/superheroo-admin/releases/$RELEASE_ID/"
ssh "$TARGET_HOST" "ln -sfn /var/www/superheroo-admin/releases/$RELEASE_ID /var/www/superheroo-admin/current && chown -R root:root /var/www/superheroo-admin"

echo "==> Step 5: Installing systemd service units"
scp -p "$HELP_ROOT/Backend/deploy/superheroo-api.service" "$TARGET_HOST:/etc/systemd/system/superheroo-api.service"
scp -p "$HELP_ROOT/Realtime/deploy/superheroo-realtime.service" "$TARGET_HOST:/etc/systemd/system/superheroo-realtime.service"
scp -p "$HELP_ROOT/Backend/deploy/livekit/livekit-server.service" "$TARGET_HOST:/etc/systemd/system/livekit-server.service"

ssh "$TARGET_HOST" 'bash -s' << 'REMOTE_SERVICES'
set -euo pipefail
systemctl daemon-reload
systemctl enable rabbitmq-server
systemctl restart rabbitmq-server
systemctl enable livekit-server
systemctl restart livekit-server
systemctl enable superheroo-realtime
systemctl restart superheroo-realtime
systemctl enable superheroo-api
systemctl restart superheroo-api
REMOTE_SERVICES

echo "==> Step 6: Initial Nginx HTTP Setup"
ssh "$TARGET_HOST" 'bash -s' << 'REMOTE_NGINX'
set -euo pipefail

cat > /etc/nginx/sites-available/superheroo-bootstrap.conf << 'CONF'
server {
    listen 80 default_server;
    listen [::]:80 default_server;
    server_name _;

    location ^~ /.well-known/acme-challenge/ {
        root /var/www/html;
        default_type text/plain;
    }

    location / {
        proxy_pass http://127.0.0.1:8081;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
CONF

rm -f /etc/nginx/sites-enabled/default
ln -sfn /etc/nginx/sites-available/superheroo-bootstrap.conf /etc/nginx/sites-enabled/superheroo-bootstrap.conf
nginx -t
systemctl restart nginx
REMOTE_NGINX

echo "==> Step 7: Configuring UFW Firewall"
ssh "$TARGET_HOST" 'bash -s' << 'REMOTE_FW'
set -euo pipefail
ufw allow 22/tcp
ufw allow 80/tcp
ufw allow 443/tcp
ufw allow 7881/tcp
ufw allow 7882/udp
ufw allow 5349/tcp
ufw --force enable
ufw status verbose
REMOTE_FW

echo "==> Server Provisioning Complete!"
