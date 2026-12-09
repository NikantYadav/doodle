# Frizz: setup guide (beginner friendly)

Do the steps in order. Each part takes 5–15 minutes.

---

## Part 1: Get your keys

**1. Gemini key (free)**
- Open https://aistudio.google.com/apikey and sign in with Google.
- Click **Create API key** and copy it somewhere safe.
- Make sure your use of the Gemini API follows Google's Gemini API terms of service and usage policies. That is your responsibility.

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

### Optional: make "play a song" tidy up reliably (free, QStash)
When you ask for a song, Frizz plays it from a one-song playlist so Spotify carries on with similar music afterwards. The song
starts first; creating the next empty playlist and removing the old one happen right after. Vercel may cut that part off. Nothing
breaks if it does (the next song then plays from its album, so Spotify carries on from the album rather than similar music, and the leftovers are cleared), but **Upstash QStash** makes it certain: it
calls your hub back and retries. It is free (1,000 messages a day, about one per song).

**Easiest, from Vercel** (you already have Upstash there):
1. Vercel -> **Integrations / Marketplace** -> **Upstash QStash/Workflow** -> **Install**. Pick the **Free** plan.
2. Choose your Frizz project to link it. The integration adds the settings for you.
3. In **Settings -> Environment Variables** check that `QSTASH_TOKEN` and `QSTASH_URL` are there (those two are the only ones the hub
   uses; ignore the Next.js and SDK steps on the integration page), then **redeploy**.

**Or by hand:** sign in at https://console.upstash.com (free, no card) -> **QStash** tab -> **Quickstart**, copy `QSTASH_TOKEN` and
`QSTASH_URL` (the token only works with the address of its region) and add both in Vercel as above, then redeploy.

**Check it:** play a song, then in the Upstash console open **QStash -> Logs**. A message to `.../api/spotify/housekeeping/...`
marked **delivered** means it works.

Not needed on your PC: QStash can only reach a public address, so a local hub does this part itself.

---

## Part 6: Make it an always-on speaker

- **Battery:** Settings → Battery → **Protect battery** (stops at 85%). Important for a tablet that's always plugged in.
- **Battery:** Settings → Battery → Background usage limits → add Frizz to **Never sleeping apps**.
- **Screen:** keep it plugged in. The Frizz screen stays on at your normal brightness.
- **After a restart:** open the Frizz app once if it says "Microphone blocked".
- Connect a Bluetooth speaker for better sound (optional).

---

## Part 7 (optional): YouTube, articles and LifeOS

Each feature switches itself on when its setting exists and stays off (cleanly, no errors) when it does not. Put the
settings in `hub/.env` for your PC, and in **Vercel -> your project -> Settings -> Environment Variables** for the
online hub (then redeploy once).

### Web search ("what's the score?", "look this up")

Frizz searches the web with **Tavily**, which has a free plan (1,000 searches a month, no credit card).

1. Go to https://app.tavily.com and sign up (Google or email).
2. On the dashboard, copy your API key. It starts with `tvly-`.
3. Add `TAVILY_API_KEY=tvly-your-key` to `hub/.env` (and to Vercel's Environment Variables, then redeploy).

That is all. Frizz counts its own searches and stops at 950 per month so you never hit the limit by surprise. Without the key Frizz
just does not offer web search (it will not pretend to). Google's own search feature is **not** used: it has no free quota.

### YouTube videos ("play a video about ...")

1. Open https://console.cloud.google.com/ and create a project (or pick one). It is free.
2. Menu -> **APIs & Services -> Library**, search for **YouTube Data API v3**, click it, then **Enable**.
3. **APIs & Services -> Credentials -> Create credentials -> API key**. Copy the key.
4. Optional but sensible: click the key -> **API restrictions -> Restrict key -> YouTube Data API v3**.
5. Add `YOUTUBE_API_KEY=your-key` (and, if you like, `YOUTUBE_REGION=IN` or your country code).

The free quota is plenty for home use. The hub caches results and stops searching for the day if Google says the quota is
used up. Only videos that the owner allows to be embedded are played.

### Articles ("read me something good")

Add `SUBSTACK_FEEDS` with the newsletters you like, separated by commas. Each entry can be just the Substack name
(`astralcodexten`), a custom domain (`www.noahpinion.blog`) or the full feed address (`https://example.substack.com/feed`).
You can then say "find me an article about sleep" or "open the best post from Noahpinion". Frizz only offers pages it has
really fetched, prefers ones that are free to read, and never bypasses a paywall: if a post is cut off it tells you and
gives the link. Without `SUBSTACK_FEEDS` it finds articles with Tavily web search (see the next section).

### LifeOS (read only)

If you run your own LifeOS server, add these three settings and Frizz can read you today's plan, tasks, habits and so on:

```
LIFEOS_URL=https://your-lifeos.example.com
LIFEOS_EMAIL=you@example.com
LIFEOS_PASSWORD=your-password
```

Frizz can only **read** (it never changes anything), keeps people and private health entries out of what it says, and
turns the tool off while guest mode is on. On Vercel, mark `LIFEOS_PASSWORD` as **Sensitive**.

With LifeOS set up, the tablet's home screen shows what is on now, what is next and what is left, and Frizz speaks up
**without being asked** (never in guest mode). Everything about that (which blocks, what times, quiet hours, voice or
chime, or off) is in the app under **Settings > LifeOS**. It needs the matching app and hub versions.

### Tokens fetched ahead of time (advanced, normally leave alone)

`FRIZZ_TOKEN_NEW_SESSION_MIN` (default 240) is how long a fetched voice token can still start a session, and
`FRIZZ_TOKEN_SESSION_MIN` (default 30) is how long one conversation may run. Google allows at most just under 20 hours.

### Pictures and diagrams on screen

Nothing to set up. Ask "show me how the solar system is arranged" or "draw the water cycle" and Frizz draws it on the screen while it talks.
Say "close" to go back. It needs no extra key.

## Optional: use several Gemini keys (more headroom, automatic failover)

If you hit the free limits, the hub can rotate between several keys: it spreads the load and, when one key is rate limited,
switches to another (the tablet shows "Switching Gemini key…").

> **IMPORTANT: Gemini limits are per Google Cloud *project*, not per key.** Two keys in the same project share one
> quota, so rotating them does nothing. Each extra key must be created in its **own new project**.

1. Open https://aistudio.google.com/apikey.
2. Click **Create API key**. In the dialog choose **Create key in new project** (not an existing project). Copy the key.
3. Repeat for as many keys as you want (2 to 4 is plenty).
4. Put them all in one line, separated by commas, with no spaces, in `hub/.env` (and in Vercel → Settings → Environment Variables):
   ```
   GEMINI_API_KEYS=AIzaSy...first,AIzaSy...second,AIzaSy...third
   ```
   Your old `GEMINI_API_KEY` keeps working: if you set both, the hub uses all of them (duplicates are ignored).
5. Optional: tell the hub each key's budget, so it avoids a key before Google blocks it (see the rate limit page in AI Studio for
   your real numbers):
   ```
   GEMINI_KEY_LIMITS=rpm=10,rpd=500,sessions_per_day=200
   ```
   `rpm` = requests per minute, `rpd` = requests per day, `sessions_per_day` = voice conversations per day, per key.
   Daily counters reset at midnight **Pacific time**, like Google's.
6. Restart the hub / redeploy (`vercel --prod`), then check it:
   ```
   curl -H "X-Frizz-Key: <your FRIZZ_DEVICE_KEY>" https://<your-vercel-url>/api/keys
   ```
   You will see each key as a short id (never the key itself), how much it has used, and whether it is cooling down.

Use of the Gemini API must comply with Google's Gemini API terms and usage policies; make sure that the way you use several
keys and projects does so (check the current terms before relying on this).

---

## Good to know: models fall back automatically

Each Gemini model has its own free quota. When one is used up, Frizz moves on to the next model by itself, so you rarely see
a limit error. Order (best first), for text: `gemini-3.5-flash-lite`, `gemini-3.8-flash`, `gemini-4-hydrogen`,
`gemini-3.6-flash`, `gemini-3-flash-preview`; for voice: `gemini-4-live`, `gemini-3.8-live`, `gemini-3.1-flash-live-preview`.
It always tries the first model on all your keys before using the next one. To change the order or the models, edit
`GEMINI_TEXT_MODELS` and `GEMINI_LIVE_MODELS` in `hub/.env` (and on Vercel), comma separated. Do not add weak models
(Gemma, 2.x). A model name that doesn't exist is skipped automatically for a day.

---

## Troubleshooting

| Problem | Fix |
|---|---|
| Error about the model / session fails | In AI Studio, check the current Live model names and put them (best first, comma separated) in `GEMINI_LIVE_MODELS` (in `.env` or on Vercel). A wrong name is skipped automatically; `GET /api/keys` shows which models are unavailable. |
| Tablet can't connect to Gemini | Set `FRIZZ_LOCK_TOKEN=0` and restart or redeploy the hub. |
| "Hey Jarvis" doesn't wake it | Frizz Settings → raise **Sensitivity**. |
| It wakes up by itself | Lower **Sensitivity**. |
| Spotify says no device | Open Spotify on the tablet and play anything once. |
| Old "Frizz" playlists pile up in Spotify | Set up QStash (Part 5), or check Vercel's logs for `spotify: could not remove playlist`. |
| "401 Unauthorized" | The device key on the tablet doesn't match the hub's `FRIZZ_DEVICE_KEY`. |
| Rate limit / quota error | The free Gemini limit was hit. Wait a bit, add billing in AI Studio, or add more keys (each in its own project, see "Optional: use several Gemini keys"). |
| Frizz says it can't search the web | `TAVILY_API_KEY` is missing or rejected, or this month's 950 searches are used up (`GET /api/health` shows `search`). |
| YouTube says "not set up" or nothing plays | `YOUTUBE_API_KEY` is missing, the API is not enabled for that project, or today's quota is used up (it resets at midnight Pacific time). |
| LifeOS says it is locked or unavailable | The hub backs off for a few hours after a failed or locked login. Check `LIFEOS_*`, then redeploy to retry sooner. |
| "All Gemini keys are rate limited; next available in N s" | Every key is cooling down or at its limit. Wait N seconds, or add another key. `GET /api/keys` shows why each key is unavailable. |

**Never share your `.env` file or keys.** If one leaks, delete it and make a new one.
