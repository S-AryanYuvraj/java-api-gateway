# AWS EC2 deployment

Notes for deploying the service on a single EC2 instance with Docker
Compose and an Nginx reverse proxy. The repository is deploy-ready; no
public AWS demo is currently running. EC2, EBS, and Elastic IPs can cost
money outside free-tier limits, so check AWS billing before and after, and
stop the instance when it is not needed.

## 1. Launch EC2
- Ubuntu 24.04, t3.small or similar, key pair you control.
- Security group inbound: 22 (SSH, your IP only), 80 (HTTP), 443 (HTTPS).
  Do NOT open 8080 or 6379 publicly; the gateway binds to localhost,
  Redis is not published to the host at all, and Nginx is the only public
  entry point.
- Allocate an Elastic IP only if you want a stable address (optional, may cost).

## 2. Install Docker on EC2
```bash
sudo apt update && sudo apt install -y docker.io docker-compose-v2 nginx git
sudo usermod -aG docker $USER   # log out/in after this
```

## 3. Clone and configure
```bash
git clone https://github.com/S-AryanYuvraj/java-api-gateway.git app && cd app
cp .env.example .env   # then edit .env; never commit it (it is gitignored)
# Set GATEWAY_RATE_LIMIT_STORE=redis in .env for shared Redis limiting.
docker compose up --build -d
curl http://127.0.0.1:8080/health
```

The Compose file binds the gateway to `127.0.0.1:8080` and sets
`GATEWAY_TRUST_FORWARDED_FOR=true`. That is safe only in this topology:
nothing except the local Nginx can reach the gateway port, and the Nginx
config below overwrites `X-Forwarded-For` with the real client address, so
callers cannot spoof their IP to dodge the per-IP rate-limit ceiling. Do
not publish the gateway port publicly with that flag on.

Redis runs without a password but is reachable only from the gateway over
the Compose network. It has no published host port. Keep it that way; if
Redis ever needs to be reachable from elsewhere, set a password and TLS
first.

## 4. Nginx reverse proxy
Copy `deploy/nginx.conf.example` to `/etc/nginx/sites-available/app`,
replace `your-domain.example`, symlink into sites-enabled, remove the
default site if it conflicts, then:
```bash
sudo ln -s /etc/nginx/sites-available/app /etc/nginx/sites-enabled/app
sudo rm -f /etc/nginx/sites-enabled/default
sudo nginx -t && sudo systemctl reload nginx
```

## 5. HTTPS
Point DNS at the EC2 public IP, then use Certbot:
```bash
sudo apt install -y certbot python3-certbot-nginx
sudo certbot --nginx -d your-domain.example
```
If no domain is configured, serve HTTP only.

## 6. Verify and operate
```bash
docker compose ps
docker compose logs -f --tail=100
curl http://127.0.0.1:8080/health
curl -H "X-Api-Key: demo" http://127.0.0.1:8080/api/demo -i
```
Update: `git pull && docker compose up --build -d`.
Stop/cost control: `docker compose down`, and stop the EC2 instance in the
AWS console when not demoing.

## How the pieces sit
EC2 runs Docker Compose; Nginx terminates public HTTP/HTTPS and proxies to
the gateway on localhost:8080; Redis stays on the private Compose network.
Rate-limit state is ephemeral, so Redis persistence is disabled in Compose.
If traffic grows, the first scaling step is running the gateway with the
Redis store so limits stay shared across instances; anything beyond a
single host is future work, not part of the current setup.
