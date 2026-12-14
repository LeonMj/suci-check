# SUCI Check

[正體中文](README.md) | English

Checks the SIM card or eSIM in your phone: on 5G SA, will it encrypt the subscriber identity (IMSI) into a SUCI?

An Android app that reads the card through [Shizuku](https://shizuku.rikka.app/). It only sends read commands and changes nothing on the card.

## Why

Subscriber identity privacy on 5G SA (SUCI) needs help from the SIM card: the card has to carry the 5G files and the carrier's public key. After a carrier hands out a "5G SA SIM", nothing on the phone tells you which kind of card you got. Where there is no SA signal yet, old and new cards both fail to connect, so you cannot tell them apart that way either.

This app reads the card directly. In a few seconds you know whether it has what SUCI encryption needs.

## What it reads

Following 3GPP TS 31.102, under the USIM application:

| Item | Location | Used for |
|---|---|---|
| USIM service table | EF_UST (6F38) | Whether services 122–125 are on |
| 5G directory | DF_5GS (5FC0) | Whether it exists |
| Routing Indicator | EF_Routing_Indicator (4F0A) | Display only |
| SUCI calculation data | EF_SUCI_Calc_Info (4F07) | Protection scheme priority and whether a public key is present |
| GET IDENTITY command | `80 78 00 01 00` | Asks the card to calculate a SUCI once, to see which protection scheme it really uses |

GET IDENTITY is only sent when the card declares services 124 and 125.

## How the verdict is reached

| Verdict | Condition |
|---|---|
| SUCI encryption, calculated by the SIM | Services 124 and 125 are on, GET IDENTITY returns Profile A or Profile B, and the scheme output has the right length and format (Profile A: at least 41 bytes; Profile B: at least 42 bytes, starting with 02 or 03) |
| SUCI encryption, calculated by the phone | Service 124 is on and 125 is off, the first scheme in EF_SUCI_Calc_Info is Profile A or Profile B, and the public key it points to exists and matches the scheme in length and format |
| No SUCI encryption | Service 124 is off, or the protection scheme is the null scheme, or a scheme is listed but no public key is stored (TS 33.501 6.12.2: the phone then uses the null scheme) |
| Could not tell | A required file could not be read; GET IDENTITY failed; service 125 is on but 124 is off (the service table contradicts itself); the scheme is not null, Profile A or Profile B; or the scheme output or public key does not match the scheme |

Files are read in chunks of at most 255 bytes, using the file size from the select response. Only when the card gives no size is the file read in one go.

When Shizuku runs as root, the card reader service first drops itself to the shell identity (uid 2000). Reading the card does not need root.

"No SUCI encryption" means this card can only use the null scheme on 5G SA, so the IMSI is sent unencrypted.

## Limits

- It only checks the SIM card itself. Whether you can connect to 5G SA also depends on your carrier's network and plan.
- For eSIM, only the profile that is enabled right now can be read.
- For cards where the phone calculates the SUCI, the phone also has to support that protection scheme. This app cannot tell whether it does.

## Safety and privacy

- The privileged part (`CardReaderService`) only lets through SELECT, READ BINARY, READ RECORD, GET RESPONSE, and the GET IDENTITY that asks for a SUCI. Writes, PIN verification, authentication and administrative commands are all blocked.
- It does not read the IMSI, the ICCID or any key.
- The scheme output in the GET IDENTITY response is not kept; the log only records its length. With the null scheme, that part is the subscriber number in clear text.
- The app has no network permission.
- "Copy report" puts the result on the clipboard. It contains the phone model, Android version, carrier name and code, and the card's responses. Sharing it is up to you.

## Requirements

- Android 13 or later
- Shizuku 11 or later, started with root or adb

## Usage

1. Start Shizuku.
2. Open SUCI Check and tap "Allow Shizuku".
3. Tap "Read SIM cards". Each slot gets one verdict, with details below it.

## Tested on

| Item | Version |
|---|---|
| Phone | OnePlus 13 (CPH2653 firmware) |
| System | OxygenOS 16.0.10.600, Android 16 |
| Shizuku | 13.6.0, started with root (KernelSU) |

- Tested in the app, negative case: one eSIM and one physical SIM without 5G files. Both were reported as "no SUCI encryption".
- Tested in the app, positive case: one 5G SA eSIM, reported as "SUCI encryption: yes (Profile A)", calculated by the SIM.
- Cards where the phone calculates the SUCI, and Profile B cards, were not available. Those paths only have unit tests.
- Shizuku started with adb has not been tested. On a rooted phone, the same calls work when run as the shell user (uid 2000), but that is not a real adb environment.
- The telephony service interface can differ between Android versions. The code targets the signatures used since Android 13 and has only been run on Android 16.

## Command line

You can also read a card without the screen, for debugging. Run it as root or as the shell user:

```sh
CLASSPATH=$(pm path im.hiroki.sucicheck | cut -d: -f2) \
  app_process / im.hiroki.sucicheck.Cli <subId>...
```

## Building

You need a JDK and the Android SDK (platform 36). It has been built with JDK 25.

```sh
./gradlew testDebugUnitTest assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.
