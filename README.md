# 👋🧩 SHEIN Auto Patches

Morphe patches for the SHEIN shopping app (`com.zzkko`).

## ❓ About

Currently contains one patch: **Auto claim daily coins**.

When the SHEIN app starts or returns to the foreground (including after sign-in), the patch tries to claim the daily coins reward once per account per day. It hooks the app's `Application.onCreate()` and keeps a once-per-day guard in a `SharedPreferences` file (`morphe_shein_daily_coins`).

Details verified from the public SHEIN APK `com.zzkko` 15.8.2 (versionCode 2997):

- Application class: `com.zzkko.app.ZzkkoApplication`.
- Account id: `SharedPref.getMemberId(Context)`, stored in MMKV `userInfo` under key `member_id`.
- Token: `SharedPref.getUserToken(Context)`, stored in the default MMKV under key `key_user_token`.
- Status check: `POST https://api-service.shein.com/user/checkin/show_widget` with body `{"time_zone":"<device time zone>"}`. Headers come from the app's own `HeaderUtil.addGlobalHeaderToSingleRequest(...)` (`token`, `sessionkey`, `NewUid`, `SmDeviceId`, `armorToken`, `user-agent` and the other global headers).
- Claim: SHEIN has no native claim API. The app opens the H5 page `https://api-shein.shein.com/h5/check_in` (cached in MMKV `regulars_mmkv_id` / `key_check_in_url_v2`), which sends the claim request. The patch loads that page in an invisible WebView after the status check says the account is not checked in today.

After the run, the patch shows a short popup message: "already done today" if the status check says the reward is claimed, "claiming coins..." when the H5 page opens, and "done today" or "could not confirm" after it checks the status again. A popup is used instead of a system notification because it needs no notification permission.

The popup and the H5 claim step have not been tested on a device.

### How to use these patches

Click the button below, or manually add this repo url to Morphe Manager: https://github.com/FellInLoveWithMyBed/shein-auto-patches

<a href="https://morphe.software/add-source?github=FellInLoveWithMyBed/shein-auto-patches">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## 🩹 Patches list

<!-- PATCHES_START -->
> **[v1.1.0](https://github.com/FellInLoveWithMyBed/shein-auto-patches/releases/tag/v1.1.0)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`main`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **1 app**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**SHEIN**](PATCHES.md#shein-comzzkko) | 1 | — | [`com.zzkko`](https://play.google.com/store/apps/details?id=com.zzkko) |
<!-- PATCHES_END -->

### 🛠️ Building locally

- Run `./gradlew buildAndroid`
- The built patches .mpp file is found in `patches/build/libs/patches-*.mpp`
- Patch the mpp file using [Morphe-Desktop](https://github.com/MorpheApp/morphe-desktop)
  like any other patch bundle.

See the [Morphe documentation](https://morphe-documentation.morphe.software/) for more information.

## 📜 License

SHEIN Auto Patches are licensed under the [GNU General Public License v3.0](LICENSE)
