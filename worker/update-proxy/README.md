# OpenUltron Private Update Proxy (Cloudflare Worker)

This Worker lets your Android app check and download APK updates from your **private** GitHub repository without ever embedding a GitHub token inside the APK or exposing releases publicly.

```
Android App  --[UPDATE_PASSWORD]-->  Cloudflare Worker  --[GITHUB_TOKEN]-->  Private GitHub Releases  -->  APK stream
```

## Deploy steps (5 minutes)

1. **Make your GitHub repo private** (if not already):
   - GitHub → `haritrader25-source/OpenUltron` → **Settings** → **Danger Zone** → **Change visibility** → **Make private**.

2. **Create a fine-grained GitHub Personal Access Token** (read-only):
   - GitHub → **Settings** → **Developer settings** → **Personal access tokens** → **Fine-grained tokens** → **Generate new token**.
   - Repository access: **Only select repositories** → `haritrader25-source/OpenUltron`.
   - Permissions → **Repository permissions** → **Contents: Read-only** (nothing else needed).
   - Copy the token (you will paste it straight into Cloudflare, never into the app or repo).

3. **Deploy the Worker** from `worker/update-proxy/`:
   ```bash
   cd worker/update-proxy
   npx wrangler login
   npx wrangler deploy
   ```
   Copy the deployed URL (e.g. `https://openultron-update-proxy.<your-subdomain>.workers.dev`).

4. **Store both secrets ONLY in Cloudflare Worker**:
   ```bash
   npx wrangler secret put GITHUB_TOKEN
   # paste your fine-grained read-only GitHub token

   npx wrangler secret put UPDATE_PASSWORD
   # enter a strong password you choose (you'll enter it once in the app)
   ```

5. **Configure the app once**:
   - Open Ultron on your phone → **Settings** → **App & Backup** → **Private Update Server**.
   - Paste your Worker URL (e.g. `https://openultron-update-proxy.<subdomain>.workers.dev`).
   - Enter your `UPDATE_PASSWORD` → tap **Save update server**.
   - It is stored encrypted inside Android Keystore and excluded from backups.

## Test the Worker

```bash
curl -H "Authorization: Bearer YOUR_UPDATE_PASSWORD" https://YOUR-WORKER.workers.dev/latest
```

Expected response:
```json
{
  "version": "1.0.6",
  "versionName": "1.0.6",
  "tag": "v1.0.6",
  "changelog": "...",
  "apkName": "Ultron-1.0.6.apk",
  "size": 163701807,
  "assetId": "...",
  "publishedAt": "..."
}
```
Without the password (or with a wrong password), it returns `401 Unauthorized`.
