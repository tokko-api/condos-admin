#!/usr/bin/env bash
# Bootstrap del droplet NUEVO de producción (S2-08, D2). Ubuntu 24.04 LTS.
# Se ejecuta UNA vez como root recién creado el droplet (con la llave SSH de Jorge ya
# cargada por DigitalOcean en /root/.ssh/authorized_keys). Es idempotente.
#
#   ADMIN_USER=jorge ADMIN_SSH_CIDR=<tu.ip.pub.lica>/32 bash bootstrap-server.sh
#
# Hace: actualizaciones + unattended-upgrades, usuario admin (sudo, llave de root),
# usuario `deploy` (sin sudo general; solo los 3 scripts por sudoers), SSH endurecido,
# ufw (22 restringido si se da ADMIN_SSH_CIDR, 80, 443), fail2ban, Docker desde el repo
# oficial con llave GPG (sin `curl | sh`), log-rotation de Docker, age, swap 2 GB y la
# estructura /opt/condos. NO crea secretos: eso es GO-LIVE §4, a mano y en el servidor.
set -euo pipefail

ADMIN_USER="${ADMIN_USER:?define ADMIN_USER (p. ej. jorge)}"
ADMIN_SSH_CIDR="${ADMIN_SSH_CIDR:-}"
[[ "$(id -u)" == "0" ]] || { echo "ejecutar como root" >&2; exit 1; }
[[ "$ADMIN_USER" =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || { echo "ADMIN_USER inválido" >&2; exit 1; }
. /etc/os-release
[[ "$ID" == "ubuntu" ]] || { echo "solo Ubuntu" >&2; exit 1; }
export DEBIAN_FRONTEND=noninteractive

echo "== 1. Paquetes base y actualizaciones automáticas de seguridad"
apt-get update -q
apt-get upgrade -yq
apt-get install -yq ca-certificates curl gnupg ufw fail2ban unattended-upgrades age jq python3
dpkg-reconfigure -f noninteractive unattended-upgrades
timedatectl set-timezone UTC

echo "== 2. Usuarios"
if ! id "$ADMIN_USER" >/dev/null 2>&1; then
  adduser --disabled-password --gecos "" "$ADMIN_USER"
fi
usermod -aG sudo "$ADMIN_USER"
install -d -m 700 -o "$ADMIN_USER" -g "$ADMIN_USER" "/home/$ADMIN_USER/.ssh"
if [[ ! -s "/home/$ADMIN_USER/.ssh/authorized_keys" ]]; then
  install -m 600 -o "$ADMIN_USER" -g "$ADMIN_USER" /root/.ssh/authorized_keys "/home/$ADMIN_USER/.ssh/authorized_keys"
fi
echo "   -> define la contraseña de sudo de $ADMIN_USER con: passwd $ADMIN_USER"

if ! id deploy >/dev/null 2>&1; then
  adduser --disabled-password --gecos "" deploy
fi
# S2-11 (S2-SEC-07): la llave de `deploy` vive en /etc/ssh/authorized_keys/deploy, de root y 644:
# `deploy` NO puede modificarla aunque escapara del command= forzado (ver AuthorizedKeysFile abajo).
install -d -m 755 -o root -g root /etc/ssh/authorized_keys
touch /etc/ssh/authorized_keys/deploy
chown root:root /etc/ssh/authorized_keys/deploy
chmod 644 /etc/ssh/authorized_keys/deploy
rm -f /home/deploy/.ssh/authorized_keys
# `deploy` NO está en el grupo docker (equivale a root). Solo puede ejecutar estos scripts:
cat > /etc/sudoers.d/condos-deploy <<'EOF'
# S2-07: el usuario deploy solo ejecuta los scripts de despliegue (dueño root, no editables).
deploy ALL=(root) NOPASSWD: /opt/condos/deploy/deploy.sh, /opt/condos/deploy/rollback.sh
Defaults:deploy !requiretty
EOF
chmod 440 /etc/sudoers.d/condos-deploy
visudo -cf /etc/sudoers.d/condos-deploy

echo "== 3. SSH endurecido"
cat > /etc/ssh/sshd_config.d/10-condos.conf <<EOF
PermitRootLogin no
PasswordAuthentication no
KbdInteractiveAuthentication no
PubkeyAuthentication yes
AuthenticationMethods publickey
MaxAuthTries 3
LoginGraceTime 30
X11Forwarding no
AllowAgentForwarding no
AllowTcpForwarding no
AllowUsers ${ADMIN_USER} deploy
Match User ${ADMIN_USER}
    AllowTcpForwarding local
Match User deploy
    AuthorizedKeysFile /etc/ssh/authorized_keys/%u
EOF
sshd -t
systemctl reload ssh

echo "== 4. Firewall (ufw) y fail2ban"
ufw --force reset >/dev/null
ufw default deny incoming
ufw default allow outgoing
if [[ -n "$ADMIN_SSH_CIDR" ]]; then
  ufw allow from "$ADMIN_SSH_CIDR" to any port 22 proto tcp
else
  echo "   AVISO: SSH abierto a todo internet; restríngelo también en el Cloud Firewall de DO"
  ufw limit 22/tcp
fi
ufw allow 80/tcp
ufw allow 443/tcp
ufw --force enable
cat > /etc/fail2ban/jail.d/sshd.local <<'EOF'
[sshd]
enabled = true
maxretry = 4
bantime = 1h
EOF
systemctl enable --now fail2ban
systemctl restart fail2ban

echo "== 5. Docker (repo oficial, llave GPG verificada por apt)"
install -m 0755 -d /etc/apt/keyrings
if [[ ! -s /etc/apt/keyrings/docker.asc ]]; then
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
fi
# Huella publicada por Docker: 9DC8 5822 9FC7 DD38 854A  E2D8 8D81 803C 0EBF CD88
gpg --show-keys --with-colons /etc/apt/keyrings/docker.asc | grep -q '^fpr:::::::::9DC858229FC7DD38854AE2D88D81803C0EBFCD88:' \
  || { echo "la huella de la llave de Docker NO coincide" >&2; exit 1; }
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu ${VERSION_CODENAME} stable" \
  > /etc/apt/sources.list.d/docker.list
apt-get update -q
apt-get install -yq docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
install -d -m 755 /etc/docker
cat > /etc/docker/daemon.json <<'EOF'
{
  "log-driver": "json-file",
  "log-opts": { "max-size": "10m", "max-file": "5" },
  "live-restore": true,
  "no-new-privileges": true
}
EOF
systemctl enable --now docker
systemctl restart docker

echo "== 6. Swap de 2 GB (las JVM en 4 GB de RAM)"
if ! swapon --show | grep -q /swapfile; then
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  sysctl -w vm.swappiness=10 >/dev/null
  echo 'vm.swappiness=10' > /etc/sysctl.d/99-condos.conf
fi

echo "== 7. Estructura /opt/condos (todo de root; deploy no puede escribir)"
install -d -m 755 -o root -g root /opt/condos /opt/condos/deploy
install -d -m 700 -o root -g root /opt/condos/secrets
install -d -m 755 -o root -g root /var/lib/condos
touch /var/log/condos-backup.log && chmod 640 /var/log/condos-backup.log

echo
echo "LISTO. Siguiente: GO-LIVE §2 (verificación) y §3 (llave de deploy, scripts, GHCR)."
echo "Verifica en OTRA terminal que entras como $ADMIN_USER ANTES de cerrar esta sesión."
