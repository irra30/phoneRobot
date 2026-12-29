#!/bin/bash
# Installs the ground station in a small Debian container on a Proxmox host, or updates it there.
# Run on your computer, from anywhere in the repo:
#
#   PVE=root@<proxmox ip> IP=<free ip>/24 GW=<router ip> deploy/proxmox.sh
#
# Optional: SSH_KEY=~/.ssh/<key>  CTID=103  STORAGE=local-lvm
# Run it again to update: it only copies the program and restarts the service (which drops
# the link for a moment, so not in flight). The password and certificate are kept.
set -euo pipefail
: "${PVE:?set PVE=root@<proxmox ip>}" "${IP:?set IP=<free ip>/24}" "${GW:?set GW=<router ip>}"
CTID=${CTID:-103}
STORAGE=${STORAGE:-local-lvm}
cd "$(dirname "$0")/../ground-station"
SSH=(ssh -o BatchMode=yes)
[ -n "${SSH_KEY:-}" ] && SSH+=(-i "$SSH_KEY" -o IdentitiesOnly=yes)

"${SSH[@]}" "$PVE" bash -s -- "$CTID" "$STORAGE" "$IP" "$GW" <<'HOST'
set -euo pipefail
CTID=$1 STORAGE=$2 IP=$3 GW=$4
if pct status "$CTID" >/dev/null 2>&1; then
  # never touch somebody else's container
  pct config "$CTID" | grep -qx 'hostname: robolink' || { echo "container $CTID exists and is not robolink" >&2; exit 1; }
else
  if ping -c1 -W1 "${IP%/*}" >/dev/null; then echo "${IP%/*} is already in use" >&2; exit 1; fi
  TMPL=$(pveam list local | awk '/debian-1[3-9]-standard/{print $1}' | tail -1)
  [ -n "$TMPL" ] || { echo "no Debian template: run 'pveam update' and 'pveam download local <debian-13-standard...>'" >&2; exit 1; }
  pct create "$CTID" "$TMPL" --hostname robolink --unprivileged 1 --features nesting=1 --onboot 1 \
    --cores 1 --memory 512 --swap 256 --rootfs "$STORAGE:8" --timezone host \
    --net0 "name=eth0,bridge=vmbr0,ip=$IP,gw=$GW"
fi
pct status "$CTID" | grep -q running || pct start "$CTID"
for _ in $(seq 30); do pct exec "$CTID" -- getent hosts deb.debian.org >/dev/null && break; sleep 1; done
HOST

COPYFILE_DISABLE=1 tar cz gcs.py sessionlog.py index.html |
  "${SSH[@]}" "$PVE" "pct exec $CTID -- sh -c 'mkdir -p /opt/robolink && tar xz --no-same-owner -C /opt/robolink'"

"${SSH[@]}" "$PVE" "pct exec $CTID -- env LC_ALL=C.UTF-8 bash -s -- ${IP%/*}" <<'CT'
set -euo pipefail
IP=$1
export DEBIAN_FRONTEND=noninteractive
if ! command -v python3 >/dev/null || ! command -v openssl >/dev/null; then
  apt-get update -qq
  apt-get install -y -qq --no-install-recommends python3 openssl >/dev/null
fi
id robolink >/dev/null 2>&1 || useradd --system --home-dir /var/lib/robolink --shell /usr/sbin/nologin robolink
install -d -m 750 -o root -g robolink /etc/robolink
if [ ! -f /etc/robolink/env ]; then
  ( umask 077
    { echo "ROBOLINK_PASSWORD=$(openssl rand -hex 8)"
      echo "# Link key, the same as in the phone app (empty = off):"
      echo "ROBOLINK_KEY="; } > /etc/robolink/env )
fi
if [ ! -f /etc/robolink/cert.pem ]; then
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 \
    -subj "/CN=RoboLink" -addext "subjectAltName=IP:$IP,DNS:robolink" -addext "extendedKeyUsage=serverAuth" \
    -keyout /etc/robolink/key.pem -out /etc/robolink/cert.pem 2>/dev/null
  chown root:robolink /etc/robolink/key.pem
  chmod 640 /etc/robolink/key.pem
fi
cat > /etc/systemd/system/robolink.service <<'UNIT'
[Unit]
Description=RoboLink ground station
After=network-online.target
Wants=network-online.target

[Service]
User=robolink
EnvironmentFile=/etc/robolink/env
StateDirectory=robolink
ExecStart=/usr/bin/python3 /opt/robolink/gcs.py --server --http 443 --redirect-http 80 --no-qgc --log-dir /var/lib/robolink/logs --tls-cert /etc/robolink/cert.pem --tls-key /etc/robolink/key.pem
AmbientCapabilities=CAP_NET_BIND_SERVICE
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable -q robolink
systemctl restart robolink
sleep 2
systemctl is-active robolink
CT

echo "Page:     https://${IP%/*}   (the certificate is self-signed: Advanced > Proceed)"
echo "Phone:    ${IP%/*}, port 5600"
echo "Password: ${SSH[*]} $PVE pct exec $CTID -- cat /etc/robolink/env"
