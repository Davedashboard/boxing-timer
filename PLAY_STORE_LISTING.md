# Google Play listing — Fight Fit

Copy-paste text for Play Console → Grow → Store presence → Main store listing.
Graphics: `store/play-icon-512.png` (app icon, 512×512) and `store/feature-graphic.png` (1024×500).

## App name (max 30)

```
Fight Fit
```

## Short description (max 80)

```
Muay Thai round timer, workouts, runs and a food diary in one. No ads.
```

## Full description (max 4000)

```
A training app built by someone who trains Muay Thai, for pad rounds, bag work, sparring, home strength sessions, runs, and keeping an eye on what you eat.

ROUND TIMER
• Set rounds, round length and rest (up to 5 minutes each, or zero rest)
• Clapper warning 10 seconds before the end of each round
• 3-2-1 countdown beeps and a proper bell
• Ready-made presets: Muay Thai 5 × 3:00, Boxing 3 × 3:00, Pro fight 12 rounds, bag sprints, skipping warm-up

WORKOUT BUILDER
• Build circuits from a library of exercises: boxing / Muay Thai, upper body, arms, legs, core and cardio
• Circuit or superset order, with sets and rest between sets
• Track the weight you use on each exercise and see it go up
• Voice announces the next exercise so you don't have to look at your phone

RUNS
• GPS run tracking with a map, splits and pace
• Voice updates for distance, time and pace

HISTORY
• Every finished workout and run logged on a calendar
• Rate how it went and add notes

FOOD
• Log breakfast, lunch, dinner and snacks
• Search a food database for calories and protein, or add your own
• See what you've eaten against what you've burned, including your workouts
• Shows whether you're on track to lose, hold or gain weight

NO NONSENSE
• No ads
• No account or sign-up
• Your data stays on your phone

Free, built for fun. Feedback welcome.
```

## Category and tags

- **App category:** Health & Fitness
- **Tags (pick up to 5):** Workout timer, Boxing, Martial arts, Running, Calorie counter

## Contact details

- **Email:** use your developer email (shown publicly on the listing)
- **Website:** https://davedashboard.github.io/boxing-timer/

## Privacy policy URL

```
https://davedashboard.github.io/boxing-timer/privacy.html
```

## Data safety form

- Does your app collect or share any of the required user data types? **No** (worth re-checking against Google's current definitions before you submit)
- Reason: workouts, runs (including GPS routes), food diary and body details are saved only on the device. There are no accounts, analytics, ads or developer servers. Food searches send only the typed search words to Open Food Facts. The optional "Sync to Claude" copies history to a GitHub repository the user sets up with their own token, only when they turn it on.

## Content rating questionnaire

- Category: **Reference, News, or Educational / All other app types** (utility)
- Answer **No** to violence, sexual content, language, controlled substances, gambling, user interaction / sharing, location sharing and purchases.
- Expected rating: **PEGI 3 / Everyone**

## Other App content answers

- Ads: **No, my app does not contain ads**
- Target audience: **18 and over** (fitness training app, keeps it out of the Families programme)
- News app: **No**
- Government app: **No**
- Health apps declaration: **Fitness / activity tracking: no**. It's a timer and doesn't record health data. If it asks, choose the general fitness option.

## Graphics checklist

- App icon: 512 × 512 PNG (use `icon-512.png`)
- Feature graphic: 1024 × 500 PNG/JPG (still needed)
- Phone screenshots: at least 2, ideally 4–6 (9:16, min 1080 px on the short side recommended)
  1. Round timer running, showing the big clock and round count
  2. Workout running, showing "Next: <exercise>"
  3. Workout builder / superset setup
  4. Presets list
  5. Exercise library

## Before uploading

Play needs a **signed release App Bundle (.aab)**. The current GitHub workflow builds a debug APK, which is fine for side-loading but Play will reject it. You need an upload key and a `bundleRelease` build first.
