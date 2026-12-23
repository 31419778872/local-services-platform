#!/usr/bin/env bash
# 禾集优选 · 农产品团购平台 —— 云服务器一键部署脚本（Docker Compose）
# 用法：将整个项目目录上传/克隆到 Linux 服务器后执行：bash deploy-cloud.sh
# 可选环境变量：
#   HTTP_PORT=80                    对外 HTTP 端口（需在云厂商安全组放行）
#   MYSQL_ROOT_PASSWORD=123456      数据库 root 密码（建议首次部署前改成强密码）
set -euo pipefail

cd "$(dirname "$0")"
HTTP_PORT="${HTTP_PORT:-80}"
export HTTP_PORT

echo "==> [1/4] checking docker ..."
if ! command -v docker >/dev/null 2>&1; then
  echo "Docker not found, installing via https://get.docker.com ..."
  curl -fsSL https://get.docker.com | sh
  systemctl enable --now docker
fi
if ! docker compose version >/dev/null 2>&1; then
  echo "docker compose plugin not found, please install docker-compose-plugin first" >&2
  exit 1
fi

echo "==> [2/4] opening local firewall port ${HTTP_PORT} (if firewall is active) ..."
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "Status: active"; then
  ufw allow "${HTTP_PORT}/tcp" >/dev/null 2>&1 || true
fi
if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
  firewall-cmd --permanent --add-port="${HTTP_PORT}/tcp" >/dev/null 2>&1 || true
  firewall-cmd --reload >/dev/null 2>&1 || true
fi

echo "==> [3/4] building image and starting stack (mysql + redis + app1/app2 + nginx) ..."
mkdir -p logs/8083 logs/8084 imgs
docker compose up -d --build

echo "==> [4/4] waiting for service health ..."
ok=0
for i in $(seq 1 60); do
  if curl -fsS "http://127.0.0.1:${HTTP_PORT}/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then
    ok=1
    break
  fi
  sleep 2
done
if [ "$ok" -ne 1 ]; then
  echo "Deployment did not become healthy in time. Showing recent logs:"
  docker compose ps
  docker compose logs --tail=50 nginx app1 app2
  exit 1
fi

docker compose ps
IP="$(curl -fsS --max-time 3 http://ifconfig.me 2>/dev/null || hostname -I | awk '{print $1}')"
echo
echo "Deployment succeeded!"
echo "Frontend  : http://${IP}:${HTTP_PORT}/"
echo "Health    : http://${IP}:${HTTP_PORT}/actuator/health"
echo "Prometheus: http://${IP}:${HTTP_PORT}/actuator/prometheus"
echo "Note: make sure the cloud security group allows TCP ${HTTP_PORT}."
