# CI placeholders

`google-services.json` here is a **fake** Firebase config for the `com.appcoholic.quran` package.
The real file stays out of the repo (`app/google-services.json` is gitignored), but the
google-services Gradle plugin is always applied and fails without one. The workflows copy this
placeholder to `app/google-services.json` only when no real file is present, so CI can build and
test debug variants. A build made with it cannot reach Firebase; never ship it.
