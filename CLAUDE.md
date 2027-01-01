# Fight Fit

Never put anyone's food, weight, workouts or other personal data in this repo. All data lives on the phone.

Dave's phone is linked to his **private** repo `Davedashboard/fight-fit-data`. To log what he says, attach that repo and follow its CLAUDE.md. Use the paste route below only for other people, or if the link is broken.

Paste route: reply with one code block for the user to copy, then **Paste from Claude** in the app (Food or You tab). It is JSON with any of these lists; every item needs a unique `id`, and dates are `YYYY-MM-DD`:

```
{"food":[{"id":"2027-01-01-b-eggs","date":"2027-01-01","meal":"b","name":"Scrambled eggs (3)","kcal":270,"p":19,"g":150}]}
```

- `food`: `meal` is b, l, d or s; optional `p` protein g, `g` grams, `alc` true/false
- `plans` (workouts to do), `log` (workouts done), `runs`, `weigh`, `edits`, `remove`: see `importPlans` in index.html

To see how the user is doing, ask them to tap **Send to Claude** on the You tab.
