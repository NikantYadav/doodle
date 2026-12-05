# Frizz: setup guide (beginner friendly)

Do the steps in order. Each part takes 5–15 minutes.

---

## Part 1: Get your keys

**1. Gemini key (free)**
- Open https://aistudio.google.com/apikey and sign in with Google.
- Click **Create API key** and copy it somewhere safe.

**2. Make a device password**
- Open a terminal and run:
  ```
  python3 -c "import secrets;print(secrets.token_urlsafe(32))"
  ```
- Copy the output. This is your **FRIZZ_DEVICE_KEY**.

**3. Spotify (optional, Premium only)**
- Open https://developer.spotify.com/dashboard → **Create app**.
- Name: `Frizz`. Redirect URI: `http://127.0.0.1:8010/api/spotify/callback`.
  You'll add the Vercel one in Part 4.
- Tick **Web API** → Save.
- Open the app → **Settings**. Copy the **Client ID** and **Client Secret**.
- Go to **User Management** and add your own Spotify email.

---

## Part 2: Test the hub on your PC

**4. Fill in the settings file**
```
cd ~/Desktop/jarvis/frizz/hub
cp .env.example .env
```
- Open `.env` in VS Code and fill in:
  - `FRIZZ_DEVICE_KEY=` your password from step 2
  - `GEMINI_API_KEY=` your key from step 1
  - `HOME_LOCATION=` your city
  - `SPOTIFY_CLIENT_ID` and `SPOTIFY_CLIENT_SECRET` (if you did step 3)
- Save.

**5. Start the hub**
```
cd ~/Desktop/jarvis/frizz/hub
source .venv/bin/activate
uvicorn api.index:app --host 0.0.0.0 --port 8010
```
- Leave this terminal open. The hub is running.

**6. Talk to it from your PC** (open a second terminal)
```
cd ~/Desktop/jarvis/frizz/hub
source .venv/bin/activate
python scripts/live_test.py --hub http://localhost:8010
```
- Wear headphones and talk: "What's the weather?" or "Remember my favourite colour is blue."
- If it answers, the brain works.
- If you get an error about the model, see **Troubleshooting** below.

---

## Part 3: Put the app on the tablet

**7. Turn on developer mode on the tablet**
- Settings → About tablet → Software information → tap **Build number** 7 times.
- Settings → **Developer options** → turn on **USB debugging**.

**8. Install the app**
- Connect the tablet to your PC with USB and tap **Allow** on the tablet.
- On the PC:
  ```
  adb devices
  ```
  You should see your tablet listed. Then:
  ```
  cd ~/Desktop/jarvis/frizz/android
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  ```

**9. Set up the app**
- Find your PC's IP address: `ip addr | grep "inet 192"`. It looks like `192.168.1.5`.
- Open **Frizz** on the tablet → Settings:
  - **Hub URL:** `http://<your-PC-IP>:8010`
  - **Device key:** your password from step 2
  - **Wake word:** Hey Jarvis
- Allow the **microphone**, and **ignore battery optimisation** when asked.
- Say **"Hey Jarvis, what time is it?"**

> The tablet and PC must be on the same Wi-Fi, and the hub from step 5 must be running.

---

## Part 4: Move the hub to Vercel (works without your PC)

**10. Install the Vercel tool and log in**
```
npm install -g vercel
vercel login
```

**11. Deploy**
```
cd ~/Desktop/jarvis/frizz/hub
vercel
```
- Answer the questions with the defaults (press Enter).
- At the end it gives you a URL like `https://frizz-hub.vercel.app`.

**12. Add storage (free)**
- Go to https://vercel.com → your project → **Storage** → **Upstash Redis** (free plan) → **Connect**.
- This adds the `KV_` keys for you.

**13. Add your keys to Vercel**
- Project → **Settings** → **Environment Variables**.
- Add the same lines from your `.env`: `FRIZZ_DEVICE_KEY`, `GEMINI_API_KEY`, `FRIZZ_TZ`, `HOME_LOCATION`, `SPOTIFY_CLIENT_ID`, `SPOTIFY_CLIENT_SECRET`, `SPOTIFY_DEVICE_NAME`.
- Then redeploy:
  ```
  vercel --prod
  ```

**14. Point the tablet to Vercel**
- Frizz app → Settings → Hub URL → `https://<your-vercel-url>`

---

## Part 5: Connect Spotify (optional)

**15.** In the Spotify dashboard → your app → Settings → add the Redirect URI:
`https://<your-vercel-url>/api/spotify/callback` → Save.

**16.** Install the **Spotify app** on the tablet and log in. Play any song once.

**17.** On any browser, open:
`https://<your-vercel-url>/api/spotify/login?key=<your FRIZZ_DEVICE_KEY>`
→ click **Agree**.

**18.** Say: **"Hey Jarvis, play my liked songs"** or **"like this song"**.

---

## Part 6: Make it an always-on speaker

- **Battery:** Settings → Battery → **Protect battery** (stops at 85%). Important for a tablet that's always plugged in.
- **Battery:** Settings → Battery → Background usage limits → add Frizz to **Never sleeping apps**.
- **Screen:** keep it plugged in. The Frizz screen stays on and dims at night.
- **After a restart:** open the Frizz app once if it says "Microphone blocked".
- Connect a Bluetooth speaker for better sound (optional).

---

## Troubleshooting

| Problem | Fix |
|---|---|
| Error about the model / session fails | In AI Studio, check the current Live model name. Put it in `GEMINI_LIVE_MODEL` (in `.env` or on Vercel). |
| Tablet can't connect to Gemini | Set `FRIZZ_LOCK_TOKEN=0` and restart or redeploy the hub. |
| "Hey Jarvis" doesn't wake it | Frizz Settings → raise **Sensitivity**. |
| It wakes up by itself | Lower **Sensitivity**. |
| Spotify says no device | Open Spotify on the tablet and play anything once. |
| "401 Unauthorized" | The device key on the tablet doesn't match the hub's `FRIZZ_DEVICE_KEY`. |
| Rate limit / quota error | The free Gemini limit was hit. Wait a bit, or add billing in AI Studio. |

**Never share your `.env` file or keys.** If one leaks, delete it and make a new one.
