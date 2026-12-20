# Roadmap

Ideas to define, refine and possibly implement later. Nothing here is scheduled yet.

## 1. Cycling credit towards the daily step goal

Problem: a day of cycling earns no steps, so the step goal and streak can be missed on very active days.

Options to choose from:
- **A. Time × rate by speed.** Ride minutes × "step equivalents per minute", with higher rates for faster average speed. Uses data the app already records.
- **B. Distance-based.** Steps per km. Simplest, but rewards fast or downhill rides that take little effort.
- **C. Energy-based (METs).** Compares the effort of cycling and walking. More principled, but needs body weight and is still an estimate.

Design notes:
- Keep real steps unchanged in storage, CSV and backup; store ride credit as a separate number.
- Show it in the goal ring as a second colour ("steps + ride credit").
- Setting to turn it on or off, and to decide whether it counts towards the streak.
- Possible small double count: the phone may register a few false steps while riding.

Open questions: which option (A, B or C); does credit count for streaks?

## 2. Hard hikes and watch data

Problem: steps on steep climbs are counted, but distance is overestimated (shorter uphill steps) and effort is under-credited.

Options:
- Elevation bonus (e.g. extra credit per metre climbed). Needs a barometer sensor or a watch; check whether the phone has one.
- Watch steps via Health Connect (Garmin and Fitbit can write steps, distance and elevation to Health Connect).
  - Health Connect can only be read while the app is open, so import would run when the app is opened.
  - Health Connect merges overlapping data by the app priority set by the user.
  - Walk & Ride keeps the larger daily total, so steps are not counted twice.
  - Possible setting: "Prefer watch steps when available".

Open questions: which watch (if any); how to credit elevation.
