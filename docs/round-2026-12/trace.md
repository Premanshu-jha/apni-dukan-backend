# Round 2026-12: where each rule change lands

Read on 19 Dec 2026 at each main: backend `4f15cf2`, partner `a191d22`, customer `1ce7857`, admin `fc07161`, websites
`ab16835`. The lists were made by searching the code for each rule's words and names (English and the five languages),
so they include lines that only mention it; whoever changes a rule checks each line. Migrations are listed for
reading: a migration that has run is never edited.

## What changes, and what must not

| Rule | Changes | Must stay |
| --- | --- | --- |
| No trade licence, no Licensed badge | Salon registration step, licence check job, its alerts and follow-up list, badge on cards and pages, owner messages `LICENCE_*`, help answers, websites' step and badge texts | **Kirana** licences (FSSAI, trade licence, Shops and Establishments), which share the same classes; old apps' fields (`registered`, `licensedUntil`) answer false and null |
| Live camera only, inside photos | Registration photo and video steps, submit's rule, help texts | Gallery for support chat files, barbers' photos and kirana bills |
| No field visits | Words ("visit"), the admin's visit issues, team roles' texts | The status name `PENDING_VISIT`; kirana's visits; a person approving each salon |
| Email makes no ticket | `TicketService.receive`, `InboundMail`, texts that say "we reply by email" or need an email to write | Proven replies to our own request emails; "New ticket by hand"; the Gmail copy the worker makes |
| WhatsApp makes no ticket | `TicketService.receiveWhatsApp` and the inbox | STOP and START |
| Walk-in messages | The 1-hour reminder goes; thank-you comes; first-message links go; the tick's words get a new version | STOP list, yeses given before and what they covered, month caps |
| Plan texts | Every place that says "reminder an hour before on WhatsApp", lists plan features or caps | Prices Rs 499, Rs 999, Rs 1,999; 150 and 300; the plan never shown to customers |

**Built on `feat/round-2026-12` (salon side):** the registration step, the licence job, its alerts and expiry messages, the follow-up
list, the badge and `licensedUntil` are off for salons by shop type (`Shop.checkable`, `LicenceCheckStore`, `ShopService.setDocument`).
Left for later: deleting the licence files salons already stored (waits for the approved policy text), and the apps' and
websites' own step and badge texts.

Two things the search turned up for whoever builds these:
- **The licence code is shared with kirana.** `LicenceCheckJob`, `LicenceRules` and `RegistrationDocType` serve both. The salon
  side is switched off by shop type, not by deleting classes.
- **The policies name these rules** (apps' privacy and terms pages, and the websites' copies). Their wording needs
  Premanshu's approval, and their dates move together.

## The lines

### Licence and the Licensed badge

**apni-dukan-backend**

- `README.md`: 14, 441, 448-454, 792, 886-887, 889, 948, 1026, 1033-1034, 1037-1039, 1074, 1090, 1106, 1276, 1284, 1287, 1295-1296, 1299-1302, 1503, 1810-1815, 2379, 2405, 2806, 2864, 2988, 3021-3022, 3038, 3040, 3202, 3204, 3208-3212, 3218, 3220, 3222, 3224, 3228, 3230-3231, 3236, 3238, 3240-3241, 3244, 3248, 3250-3253, 3255, 3257, 3259, 3266, 3268-3270, 3273, 3277, 3282-3284, 3288, 3292-3295, 3298-3300, 3302-3303, 3307-3310, 3312-3315, 4091, 4107, 4591-4592, 5061-5062, 5069
- `src/main/java/in/apnidukan/analytics/repo/AnalyticsStore.java`: 30
- `src/main/java/in/apnidukan/common/notify/SecurityAlerts.java`: 23
- `src/main/java/in/apnidukan/common/notify/TeamEmails.java`: 4
- `src/main/java/in/apnidukan/files/domain/FilePurpose.java`: 14
- `src/main/java/in/apnidukan/salon/api/BookingResponses.java`: 70-71, 176-177, 185
- `src/main/java/in/apnidukan/salon/repo/SalonCardStore.java`: 37, 65-66, 111-112, 114-116
- `src/main/java/in/apnidukan/salon/service/BookingService.java`: 330
- `src/main/java/in/apnidukan/shops/api/AdminShopDetail.java`: 4-6, 21, 31, 44-45, 88-89, 94-96, 99-100, 107
- `src/main/java/in/apnidukan/shops/api/ShopAdminController.java`: 217, 221-222, 225-228, 232, 236-238, 331
- `src/main/java/in/apnidukan/shops/api/ShopController.java`: 217, 219, 223-224, 255, 258-259, 264
- `src/main/java/in/apnidukan/shops/api/ShopRequests.java`: 3, 115
- `src/main/java/in/apnidukan/shops/api/ShopResponse.java`: 3-5, 19, 23-24, 26-27, 29-30, 32-35, 53-56, 80-85
- `src/main/java/in/apnidukan/shops/domain/LicenceCheckReason.java`: 3-4, 7-8, 11, 13, 23, 27
- `src/main/java/in/apnidukan/shops/domain/LicenceCheckStatus.java`: 3-5, 7, 9
- `src/main/java/in/apnidukan/shops/domain/RegistrationDocType.java`: 4, 7, 10-11, 17
- `src/main/java/in/apnidukan/shops/domain/ReviewReason.java`: 18-25, 36
- `src/main/java/in/apnidukan/shops/domain/Shop.java`: 25, 95-96, 99-100, 102-104, 106, 108, 110, 114, 116, 118-119, 121, 123-124, 126, 129, 132, 134, 136, 138, 140, 143, 145, 148, 150, 153, 155, 261, 265, 269-281, 286, 289, 291-292, 295, 316-318, 320-321, 329, 331, 333-335, 467, 529-530, 557, 584-586, 588-593
- `src/main/java/in/apnidukan/shops/repo/LicenceAiStore.java`: 13, 18, 38, 45, 59, 70, 76, 81, 93, 104, 110, 120, 122, 134, 140, 146, 152
- `src/main/java/in/apnidukan/shops/repo/LicenceCheckStore.java`: 3, 14, 16, 18, 22, 40-41, 47, 52, 54, 57-58, 62-63, 65, 69-75, 80, 87-91, 93, 95-98, 101, 103, 107-110, 114, 117, 119-124, 129, 131-135, 141-142, 148-150, 161-162, 165-167, 172-173, 178-181, 183, 185-186, 192-193
- `src/main/java/in/apnidukan/shops/repo/ShopRepository.java`: 55
- `src/main/java/in/apnidukan/shops/repo/ShopRetirementStore.java`: 37-38
- `src/main/java/in/apnidukan/shops/repo/ShopReviewStore.java`: 325-326, 333
- `src/main/java/in/apnidukan/shops/service/AnthropicLicenceReader.java`: 23-24, 26-27, 35, 37, 48, 52, 54, 57, 61, 72, 76, 78, 82, 95, 107, 117-118, 121, 124, 128, 131, 134, 141, 212, 219, 221, 243, 265, 267
- `src/main/java/in/apnidukan/shops/service/LicenceAiUsage.java`: 3, 5, 10
- `src/main/java/in/apnidukan/shops/service/LicenceAiWatch.java`: 4-5, 25, 28, 32, 35, 39, 44, 46, 70-71, 73, 82-87, 89, 92, 105, 113, 115-116, 144, 148, 152, 156, 158, 168, 182, 186-187, 189, 195-196, 216-218, 225, 229, 234, 239, 242-243, 249, 258-260, 262, 264, 289, 306, 309, 316-317
- `src/main/java/in/apnidukan/shops/service/LicenceCheckJob.java`: 8, 10, 34-36, 48, 51, 53, 63-64, 67-68, 73-74, 81, 85, 87, 107, 113, 120, 124, 129, 137-138, 143, 148, 154, 160-161, 169, 179-180, 183, 188, 191-193, 201, 204, 208, 213, 217, 221, 225, 234, 237, 241, 258, 263, 271, 275-277, 286, 290, 293-294, 296-297, 299-300, 302, 305, 313, 320, 323, 325-326, 331
- `src/main/java/in/apnidukan/shops/service/LicenceExpiryJob.java`: 7, 25-28, 32, 36-37, 41, 49, 64, 71, 75, 77, 83, 87, 89, 91-92, 94, 100, 104, 117-118
- `src/main/java/in/apnidukan/shops/service/LicenceExtract.java`: 6-7, 10, 15, 17, 21, 27-28, 32-34, 37
- `src/main/java/in/apnidukan/shops/service/LicenceReader.java`: 3-4, 13, 17, 21, 27, 32
- `src/main/java/in/apnidukan/shops/service/LicenceReaderConfig.java`: 11-12, 15, 18-23
- `src/main/java/in/apnidukan/shops/service/LicenceRules.java`: 3, 14, 16-19, 25, 31-32, 34, 77-78, 81, 84, 87-88, 93, 98, 101, 104, 106-107, 110, 112, 114, 117, 119, 121, 125, 128, 132, 138, 142, 145, 151, 167-168, 172-173, 177-178, 183, 196, 200, 208, 210
- `src/main/java/in/apnidukan/shops/service/PlaySubscriptions.java`: 52
- `src/main/java/in/apnidukan/shops/service/ShopAdminService.java`: 22, 73, 89, 92, 100, 104-105, 194-198, 208-214, 288, 291, 294, 297, 300-302, 306, 312, 316, 318, 322, 326, 328, 336, 344, 348, 350, 354, 372, 375, 377, 472, 716, 767, 879, 885, 891
- `src/main/java/in/apnidukan/shops/service/ShopDirectoryService.java`: 124
- `src/main/java/in/apnidukan/shops/service/ShopOwnershipService.java`: 262
- `src/main/java/in/apnidukan/shops/service/ShopRetirement.java`: 50, 64-69
- `src/main/java/in/apnidukan/shops/service/ShopService.java`: 20-22, 91, 95, 97, 103, 107, 146, 213-214, 223, 315, 318, 322, 326-327, 333-334, 336, 342, 345, 348, 361, 365, 367, 369, 426, 477, 483, 523, 568, 688-689, 695, 756, 762, 765-766
- `src/main/resources/application.properties`: 229-234, 236, 240-243, 276, 540
- `src/main/resources/db/migration/V103__privacy.sql`: 56
- `src/main/resources/db/migration/V34__salon_registration_ratings_and_follow_ups.sql`: 152-153, 157-166, 168-170
- `src/main/resources/db/migration/V35__index_registration_doc.sql`: 6-8, 11-13
- `src/main/resources/db/migration/V36__validate_registration_checks.sql`: 7-9
- `src/main/resources/db/migration/V55__licence_check.sql`: 4-11, 13-16, 18, 21-30, 33-39
- `src/main/resources/db/migration/V56__licence_check_backfill.sql`: 5, 7-9, 11-17
- `src/main/resources/db/migration/V57__index_licence_check.sql`: 5-8, 10, 12-14, 16-19, 21-24, 27
- `src/main/resources/db/migration/V58__validate_licence_check.sql`: 6-8
- `src/main/resources/db/migration/V59__licence_recheck_not_read.sql`: 4-5, 7-13, 15-16
- `src/main/resources/db/migration/V60__licence_ai_spend.sql`: 4-5, 7, 19, 31
- `src/main/resources/db/migration/V84__review_reason_codes.sql`: 7
- `src/main/resources/db/migration/V96__india_pincodes.sql`: 5
- `src/main/resources/notices/en.properties`: 119, 122, 124, 126, 135-138, 145-166
- `src/main/resources/notices/hi.properties`: 111, 114, 116, 118, 124-127, 134-155
- `src/main/resources/notices/kn.properties`: 114, 124-127, 134-155
- `src/main/resources/notices/mr.properties`: 114, 124-127, 134-155
- `src/main/resources/notices/ta.properties`: 114, 123-127, 134-155, 171
- `src/main/resources/notices/te.properties`: 111, 114, 116, 118, 124-127, 134-155
- Tests: `src/test/java/in/apnidukan/admin/AdminIntegrationTest.java`: 873, 1371; `src/test/java/in/apnidukan/common/notify/NoticeTextsTest.java`: 78, 93; `src/test/java/in/apnidukan/config/MigrationUpgradeIntegrationTest.java`: 205, 213, 228-229, 233, 239-241, 248-249, 257, 259, 261-262, 264-266, 269-270, 272, 274, 281, 312-314, 323-324, 328; `src/test/java/in/apnidukan/files/FilesIntegrationTest.java`: 186; `src/test/java/in/apnidukan/notifications/LanguagesIntegrationTest.java`: 161, 168, 172; `src/test/java/in/apnidukan/salon/SalonVisitsIntegrationTest.java`: 204, 207, 213, 215-217, 230-231, 239, 243-244, 248, 250, 252, 254, 261-263, 268, 270, 274, 277-278, 286-287, 291-292, 304, 309, 311-312, 318-322, 374-376; `src/test/java/in/apnidukan/shops/InAppSubscriptionIntegrationTest.java`: 458; `src/test/java/in/apnidukan/shops/LicenceAiAlertsIntegrationTest.java`: 7-10, 42, 45, 49-51, 58, 70, 72, 75, 78, 81, 97-98, 143, 151, 161, 165, 175, 188-189, 198, 216-218, 222, 226, 231, 233-234, 241-242, 245, 251, 255, 259, 267, 276-277, 281, 285, 290-291, 300, 307, 315-316, 329, 332, 336-337, 344, 350-351, 357, 362; `src/test/java/in/apnidukan/shops/LicenceCheckIntegrationTest.java`: 7-10, 50-51, 56-57, 62, 74, 93-94, 102-103, 130, 132-133, 139-141, 143, 145, 147, 149-150, 162, 165, 171-173, 177-178, 180, 183, 185, 187, 191-192, 198, 201-202, 205-206, 211, 213, 217, 222, 225-230, 235, 237, 241, 250, 255, 258, 262-263, 267-268, 278, 280, 287-288, 290, 294-295, 302-305, 309, 313, 315-316, 319, 321, 324, 327, 329, 332, 334, 336, 343, 347, 359-361, 363, 366, 375, 379, 401, 414, 422-424, 433, 436, 440-441, 479-480; `src/test/java/in/apnidukan/shops/ShopIntegrationTest.java`: 415, 423-426, 428, 432-435, 444-445, 452, 467, 470, 473, 475, 482; `src/test/java/in/apnidukan/shops/domain/ShopRecheckTest.java`: 81, 84-85, 89, 91-92, 94-104, 107-110, 112-113; `src/test/java/in/apnidukan/shops/service/AnthropicLicenceReaderTest.java`: 22, 38, 62, 85-86, 90, 93, 96, 121-122, 124-126, 135-140, 146, 149, 156-158, 162, 164, 169-171, 176-177, 180, 183, 186, 189, 194, 197, 202, 204, 206, 208, 213, 219; `src/test/java/in/apnidukan/shops/service/LicenceAiWatchTest.java`: 12, 14-15, 21, 31, 40; `src/test/java/in/apnidukan/shops/service/LicenceRemovalTextTest.java`: 8; `src/test/java/in/apnidukan/shops/service/LicenceRulesTest.java`: 3, 10, 13, 16-17, 22-24, 29-30, 33, 39-44, 46-47, 49-50, 52-53, 55, 60-61, 63-65, 70, 72, 75, 78-82, 84, 89-91, 93, 96, 99-102, 107, 109-111, 114, 116, 119, 124, 126-129, 131, 133-134, 140-142, 144, 150-153, 155, 157, 163-164, 166-168, 170, 174-180, 185, 187, 190, 193-197, 199-203, 205, 207-209, 211-213, 215, 217, 222-224, 226-227; `src/test/java/in/apnidukan/shops/service/ReviewTextsTest.java`: 6-7, 24, 31-32, 34, 38-41, 47, 49; `src/test/java/in/apnidukan/support/TestData.java`: 20-22, 24-25, 125-126

**apni-dukan-partner**

- `README.md`: 51, 306, 308, 811, 826, 1154, 1433, 1523-1524, 1567, 1570, 1589, 1595, 1616, 1620, 1728, 1765, 1783, 1790, 1794, 1798, 1800-1801, 1803, 1805, 1807, 1839, 1938, 1942, 1944-1955, 1957-1958, 1960-1963, 2151
- `public/sw.js`: 60, 91, 104
- `src/api/shop.ts`: 21, 79, 138-139, 149-150
- `src/api/types.ts`: 41-42, 44, 46-47, 49-50, 52, 57, 66-67, 69, 116-117, 119-121, 123-125, 127, 129
- `src/app/App.tsx`: 31, 244
- `src/features/help/howto.ts`: 95-96, 115, 126, 141-142
- `src/features/help/links.ts`: 89, 116
- `src/features/notifications/Inbox.tsx`: 57-60, 96, 98
- `src/features/profile/Profile.tsx`: 19, 82, 162
- `src/features/setup/SetupHub.tsx`: 6, 38-39
- `src/features/shop/EditGate.tsx`: 35
- `src/features/shop/Register.tsx`: 7, 17, 95, 134, 540-543, 865, 914, 985-986, 992, 1009, 1022, 1072, 1081, 1247, 1249, 1325
- `src/features/shop/RegistrationDoc.tsx`: 6, 17-18, 20-23, 25, 28-29, 34, 62-76, 80, 83, 85, 88, 90-91, 98, 103, 105-113, 117-122, 126-128, 130, 132-134, 136, 138, 140, 145, 149, 156, 171, 184-185, 190-191, 194, 198-200, 204, 208-209, 215, 219-220, 233, 240-241, 245, 251-253, 262, 264-265, 293-295, 300-302, 307, 309, 313, 321, 328, 334, 337, 347, 349, 357
- `src/features/shop/SalonDocument.tsx`: 5, 10, 13-14, 16, 48, 57, 61-62, 64-65, 67-68, 77, 80, 83, 88
- `src/features/shop/TeamReasons.tsx`: 9-12, 53-56, 68, 74-76, 84-85
- `src/i18n/en/help.json`: 155
- `src/i18n/en/howto.json`: 55-56, 75-76, 107-108
- `src/i18n/en/notifications.json`: 30-34
- `src/i18n/en/privacy.json`: 7, 26
- `src/i18n/en/profile.json`: 13, 21
- `src/i18n/en/register.json`: 93, 152-153, 160, 169, 202-203, 239-240, 242
- `src/i18n/en/review.json`: 9-12
- `src/i18n/en/server.json`: 224
- `src/i18n/en/setup.json`: 7
- `src/i18n/en/shop.json`: 134, 137-167, 169-187
- `src/i18n/hi/help.json`: 155
- `src/i18n/hi/howto.json`: 55-56, 75-76, 107-108
- `src/i18n/hi/notifications.json`: 30-34
- `src/i18n/hi/privacy.json`: 7, 26
- `src/i18n/hi/profile.json`: 13, 21
- `src/i18n/hi/register.json`: 93, 152-153, 160, 169, 202-203, 239-240, 242
- `src/i18n/hi/review.json`: 9-12
- `src/i18n/hi/server.json`: 224
- `src/i18n/hi/setup.json`: 7
- `src/i18n/hi/shop.json`: 134, 137-167, 169-187
- `src/i18n/kn/help.json`: 155
- `src/i18n/kn/howto.json`: 55-56, 75-76, 107-108
- `src/i18n/kn/notifications.json`: 31-34
- `src/i18n/kn/profile.json`: 13, 21
- `src/i18n/kn/register.json`: 93, 202-203
- `src/i18n/kn/review.json`: 9-12
- `src/i18n/kn/server.json`: 224
- `src/i18n/kn/setup.json`: 7
- `src/i18n/kn/shop.json`: 134, 139-167, 169-187
- `src/i18n/mr/day.json`: 173
- `src/i18n/mr/guide.json`: 19, 46
- `src/i18n/mr/help.json`: 155
- `src/i18n/mr/howto.json`: 20, 26, 30, 55-56, 75-76, 107-108
- `src/i18n/mr/notifications.json`: 31-34
- `src/i18n/mr/profile.json`: 4, 13, 21, 91
- `src/i18n/mr/register.json`: 93, 202-203
- `src/i18n/mr/review.json`: 9-12
- `src/i18n/mr/server.json`: 56, 224
- `src/i18n/mr/setup.json`: 7
- `src/i18n/mr/shop.json`: 134, 139-167, 169-187
- `src/i18n/mr/ui.json`: 37-38
- `src/i18n/ta/guide.json`: 19, 46
- `src/i18n/ta/help.json`: 155
- `src/i18n/ta/howto.json`: 55-56, 75-76, 107-108
- `src/i18n/ta/notifications.json`: 31-34
- `src/i18n/ta/privacy.json`: 2, 4, 7-8, 17, 26, 30, 33, 36-37
- `src/i18n/ta/profile.json`: 13, 21
- `src/i18n/ta/register.json`: 93, 202-203
- `src/i18n/ta/review.json`: 9-12
- `src/i18n/ta/server.json`: 224
- `src/i18n/ta/setup.json`: 7
- `src/i18n/ta/shop.json`: 134, 139-167, 169-187
- `src/i18n/te/help.json`: 155
- `src/i18n/te/howto.json`: 55-56, 75-76, 107-108
- `src/i18n/te/notifications.json`: 30-34
- `src/i18n/te/privacy.json`: 7, 26
- `src/i18n/te/profile.json`: 13, 21
- `src/i18n/te/register.json`: 93, 152-153, 160, 169, 202-203, 239-240, 242
- `src/i18n/te/review.json`: 9-12
- `src/i18n/te/server.json`: 224
- `src/i18n/te/setup.json`: 7
- `src/i18n/te/shop.json`: 134, 137-167, 169-187
- `src/lib/appEvents.ts`: 32-33
- `src/lib/config.ts`: 9
- `src/lib/ist.ts`: 67
- `src/lib/messageLinks.ts`: 10, 31-32, 35, 38, 42
- `src/lib/serviceIcons.ts`: 6
- Tests: `e2e/edit-code.spec.ts`: 7-8; `e2e/hours-and-ratings.spec.ts`: 71, 76; `e2e/language-fixes.spec.ts`: 57, 61, 66, 78, 86; `e2e/mockApi.ts`: 76-77, 633, 635, 674, 730-732, 735-736, 738-739, 745, 748-749, 751-752, 777-784, 1820, 1845, 1847-1848, 1889, 1891, 1895-1896, 1898-1899, 1905, 1907, 1962, 1977, 1981, 2000, 2005, 2007, 2009; `e2e/never-stuck.spec.ts`: 113, 115, 169; `e2e/register.spec.ts`: 33, 38, 70-74, 77-80, 82-83, 93; `e2e/salon-details.spec.ts`: 4, 11, 14, 16, 20, 35, 84, 86, 88-90, 92-95, 97, 100, 103-104, 108-110, 112-113, 115-116, 119, 121, 123-124, 126-129, 132, 135, 138-139, 235-236; `e2e/team-and-account.spec.ts`: 174, 188; `src/features/help/NeedHelp.test.tsx`: 137; `src/features/help/help.test.tsx`: 94, 167, 171, 183; `src/features/shop/TeamReasons.test.tsx`: 22, 24, 46, 54, 66, 68, 75, 87, 93, 95; `src/i18n/i18n.test.ts`: 36; `src/lib/lib.test.ts`: 81; `src/lib/messageLinks.test.ts`: 5, 30-33, 38, 43; `src/licencePolling.test.tsx`: 5, 7, 15, 17, 19, 21, 27; `src/partner.test.ts`: 208; `src/registration.test.ts`: 6, 127, 131, 136-137, 139-146, 149-154, 160-162, 169; `src/sw.test.ts`: 148

**apni-dukan-customer**

- `README.md`: 1288, 1295, 1297-1301
- `src/api/types.ts`: 77, 172-173, 175
- `src/features/salon/SalonList.tsx`: 212, 216, 218
- `src/features/salon/SalonPage.tsx`: 8, 144, 146-147
- `src/i18n/en/salon.json`: 41-42, 54
- `src/i18n/en/server.json`: 224
- `src/i18n/hi/salon.json`: 41-42, 54
- `src/i18n/hi/server.json`: 224
- `src/i18n/kn/salon.json`: 41-42, 54
- `src/i18n/kn/server.json`: 224
- `src/i18n/mr/home.json`: 9, 29
- `src/i18n/mr/places.json`: 10, 72, 87, 89
- `src/i18n/mr/profile.json`: 76
- `src/i18n/mr/salon.json`: 41-42, 54
- `src/i18n/mr/server.json`: 56, 224
- `src/i18n/ta/privacy.json`: 2, 4, 9, 13, 35
- `src/i18n/ta/salon.json`: 41-42, 54
- `src/i18n/ta/server.json`: 224
- `src/i18n/te/salon.json`: 47-48, 63
- `src/i18n/te/server.json`: 224
- `src/lib/salonCard.ts`: 62
- `src/lib/serviceIcons.ts`: 6
- Tests: `e2e/mockApi.ts`: 392-393, 998, 1007; `e2e/ratings.spec.ts`: 3, 12, 16, 20, 23-24, 27; `src/i18n/i18n.test.ts`: 26; `src/lib/salonCard.test.ts`: 57, 59-60

**apni-dukan-admin**

- `README.md`: 191-193, 441, 567, 776, 778-779, 785, 789, 791-792, 795-797, 924
- `src/api/admin.ts`: 34, 128, 160, 162-166, 373-374, 461-463, 466-467
- `src/api/types.ts`: 161, 182-185, 260-261, 263-264, 266-267, 270, 278, 284-285, 287, 292, 301-304, 311, 315-316, 319, 328-329, 1594
- `src/features/shops/Dashboard.tsx`: 2, 10, 15-16, 29, 31-32, 72-74, 94, 98, 106-109, 111, 114-117, 119, 121, 124-125, 128
- `src/features/shops/ShopDetail.tsx`: 15, 24, 296-297, 304, 340, 590-591, 594, 601, 625-627, 631, 633, 646, 651, 661, 675, 697, 775
- `src/features/tickets/screens.ts`: 57, 96
- `src/lib/labels.ts`: 2, 89-92, 107-110, 129, 131-134, 178-179, 181, 183-184, 189, 193-194, 198, 205-206, 209-210, 216, 275-276, 279, 282, 291, 294, 297, 303, 307, 312, 317, 325
- Tests: `e2e/detail.spec.ts`: 67, 111, 114, 157, 166, 168, 171, 174, 517, 532-533, 569, 577-578, 587-590, 592, 595, 597, 600, 603, 606, 608, 612, 615, 617, 620, 622, 668, 724, 727-728, 732, 734, 736-737, 742, 746, 749, 752, 754-755, 757, 760, 764-765; `e2e/mockApi.ts`: 149, 167-168, 177-180, 363-366, 418-419, 681, 683-684, 1750-1752, 1754-1755, 1761, 1919, 1928, 1930-1931, 1935, 2009, 2971; `src/features/tickets/screens.test.ts`: 26, 29; `src/lib/lib.test.ts`: 1-2, 68-73, 75-81, 205-206, 217-218, 345-346, 349-354, 360-361, 364, 367-368, 371

**clozest-websites**

- `customer/404.html`: 427
- `customer/contact.html`: 447
- `customer/delete-account.html`: 447
- `customer/index.html`: 635, 896-897, 902, 960, 969-970, 978, 1054
- `customer/privacy.html`: 447, 524
- `customer/terms.html`: 446
- `partner/404.html`: 426
- `partner/contact.html`: 446
- `partner/delete-account.html`: 446, 523
- `partner/delivery.html`: 446
- `partner/index.html`: 616, 1189, 1204, 1219, 1279, 1303
- `partner/privacy.html`: 446, 523
- `partner/refunds.html`: 446
- `partner/subscription.html`: 446
- `partner/terms.html`: 446
- Tests: `scripts/content-baseline.json`: 822, 932-938, 1033, 1191-1192, 1214, 1221, 1341, 2047-2048, 2070, 2077, 2197, 2672, 2843, 2867, 2869, 2874, 3911, 3915, 3930, 4781, 4831, 5606, 5796, 5913, 6455, 6482-6483, 6733, 6807, 7887, 7914-7915, 8165, 8239, 9063-9064, 9089, 9100, 9165, 9186, 9266, 9274-9275, 9288, 9298, 9304, 9308-9309, 9333, 9336


### Choosing photos or video from the gallery

**apni-dukan-backend**

- `README.md`: 102, 113, 118, 122-123, 133, 147, 4146
- `src/main/java/in/apnidukan/analytics/repo/DailyTotals.java`: 170
- `src/main/java/in/apnidukan/common/files/FileRefs.java`: 82
- `src/main/java/in/apnidukan/files/api/TicketFileController.java`: 39, 56-57
- `src/main/java/in/apnidukan/files/api/VideoUploadController.java`: 22
- `src/main/java/in/apnidukan/files/domain/FilePurpose.java`: 12
- `src/main/java/in/apnidukan/files/repo/FileDeletionStore.java`: 84-85
- `src/main/java/in/apnidukan/files/repo/VideoUploadStore.java`: 61
- `src/main/java/in/apnidukan/files/service/FileRefService.java`: 203
- `src/main/java/in/apnidukan/files/service/FileService.java`: 94, 96, 273
- `src/main/java/in/apnidukan/files/service/TicketFileService.java`: 146
- `src/main/java/in/apnidukan/files/service/VideoUploadService.java`: 44, 125, 175, 197
- `src/main/java/in/apnidukan/salon/api/SalonResponses.java`: 55
- `src/main/java/in/apnidukan/salon/domain/SalonStaff.java`: 122
- `src/main/java/in/apnidukan/salon/service/SalonSetupService.java`: 418
- `src/main/java/in/apnidukan/salon/service/SalonShopChanges.java`: 213
- `src/main/java/in/apnidukan/shops/api/ShopController.java`: 208
- `src/main/java/in/apnidukan/shops/api/ShopRequests.java`: 104
- `src/main/java/in/apnidukan/shops/domain/Shop.java`: 89-90
- `src/main/java/in/apnidukan/shops/repo/ShopRetirementStore.java`: 37
- `src/main/java/in/apnidukan/shops/repo/ShopReviewStore.java`: 325
- `src/main/java/in/apnidukan/shops/service/ShopService.java`: 275-276, 285, 289
- `src/main/resources/db/migration/V26__salon_video.sql`: 7, 32-34
- `src/main/resources/db/migration/V27__index_shop_video.sql`: 6-7
- `src/main/resources/db/migration/V28__validate_shop_video_fk.sql`: 7
- `src/main/resources/db/migration/V35__index_registration_doc.sql`: 5
- `src/main/resources/db/migration/V96__india_pincodes.sql`: 16872
- Tests: `src/test/java/in/apnidukan/admin/FieldAgentIntegrationTest.java`: 1020-1021, 1034, 1036; `src/test/java/in/apnidukan/files/SalonVideoIntegrationTest.java`: 107, 109, 118, 147, 154, 205, 280, 297, 301, 309, 323, 347, 374, 376, 418, 492, 532, 607; `src/test/java/in/apnidukan/salon/SalonBookingIntegrationTest.java`: 1238; `src/test/java/in/apnidukan/salon/SalonVisitsIntegrationTest.java`: 140, 142; `src/test/java/in/apnidukan/shops/ShopIntegrationTest.java`: 422, 424; `src/test/java/in/apnidukan/support/TestData.java`: 19

**apni-dukan-partner**

- `README.md`: 291, 294, 2064, 2212, 2215
- `android/app/src/main/AndroidManifest.xml`: 70
- `src/api/shop.ts`: 304, 361
- `src/api/types.ts`: 209, 211
- `src/components/PhotoPicker.tsx`: 17, 40, 148, 158-159, 167, 169
- `src/features/setup/StaffDetail.tsx`: 211
- `src/features/share/SharePage.tsx`: 379
- `src/features/shop/Register.tsx`: 1054, 1063
- `src/features/shop/RegistrationDoc.tsx`: 326
- `src/features/shop/SalonVideo.tsx`: 45, 249-250
- `src/i18n/en/server.json`: 229
- `src/i18n/en/shop.json`: 206-207
- `src/i18n/en/ui.json`: 21, 23-24, 27
- `src/i18n/hi/server.json`: 229
- `src/i18n/hi/shop.json`: 206-207
- `src/i18n/hi/ui.json`: 21, 23-24, 27
- `src/i18n/kn/server.json`: 229
- `src/i18n/kn/shop.json`: 206-207
- `src/i18n/kn/ui.json`: 21, 23-24, 27
- `src/i18n/mr/server.json`: 229
- `src/i18n/mr/shop.json`: 206-207
- `src/i18n/mr/ui.json`: 21, 23-24, 27
- `src/i18n/ta/server.json`: 229
- `src/i18n/ta/shop.json`: 206-207
- `src/i18n/ta/ui.json`: 21, 23-24, 27
- `src/i18n/te/server.json`: 229
- `src/i18n/te/shop.json`: 206-207
- `src/i18n/te/ui.json`: 21, 23-24, 27
- `src/lib/appShare.ts`: 41
- Tests: `e2e/mockApi.ts`: 1878-1879, 2197, 2217, 2236; `e2e/salon-details.spec.ts`: 70, 74, 80, 304; `e2e/salon-video.spec.ts`: 10, 29, 31, 54, 57, 59, 69, 88, 170, 181, 211, 222, 318

**apni-dukan-customer**

- `src/i18n/en/server.json`: 229
- `src/i18n/hi/server.json`: 229
- `src/i18n/kn/server.json`: 229
- `src/i18n/mr/server.json`: 229
- `src/i18n/ta/server.json`: 229
- `src/i18n/te/server.json`: 229


### Field visits

**apni-dukan-backend**

- `README.md`: 14, 16, 18, 104, 134, 150, 155-156, 320, 452-455, 458-464, 466, 473, 571-572, 584, 616, 618-619, 622, 624, 630, 640-641, 656-658, 662, 664-665, 669-670, 675-676, 681-682, 695, 727, 948-949, 992-993, 1026, 1044, 1107-1108, 1111, 1285, 1310, 1325, 1366, 1438, 1481, 1493, 1556, 1585-1586, 1692, 2454, 2972, 3019, 3080, 3273, 3307-3308, 3310-3312, 3967, 3970, 3977, 3979, 4015-4016, 4020, 4026-4027, 4030, 4041-4042, 4045-4046, 4048, 4122, 4126, 4129-4131, 4195, 4743, 4755, 4766, 4772, 4825, 4855, 4873, 4875, 5052-5053, 5055, 5087
- `src/main/java/in/apnidukan/auth/api/AdminTeamController.java`: 34, 139-140
- `src/main/java/in/apnidukan/auth/domain/AdminDesignation.java`: 5, 10
- `src/main/java/in/apnidukan/auth/domain/AdminRole.java`: 5
- `src/main/java/in/apnidukan/auth/domain/User.java`: 124
- `src/main/java/in/apnidukan/auth/repo/AdminPincodeStore.java`: 19
- `src/main/java/in/apnidukan/auth/service/AdminTeamService.java`: 56, 216, 295, 315, 317-319, 322, 400, 446, 636-637
- `src/main/java/in/apnidukan/auth/service/AuthService.java`: 1071
- `src/main/java/in/apnidukan/auth/service/TeamAlerts.java`: 47, 117
- `src/main/java/in/apnidukan/auth/service/UserDirectoryService.java`: 170
- `src/main/java/in/apnidukan/common/context/FieldAssignments.java`: 8, 14, 16, 19, 25
- `src/main/java/in/apnidukan/common/context/ProductReadiness.java`: 8, 20, 22
- `src/main/java/in/apnidukan/common/context/SalonFacts.java`: 6, 15, 22
- `src/main/java/in/apnidukan/common/context/ShopDirectory.java`: 137
- `src/main/java/in/apnidukan/common/context/TeamRole.java`: 10-11, 20, 22
- `src/main/java/in/apnidukan/common/context/UserDirectory.java`: 74
- `src/main/java/in/apnidukan/common/security/SecurityConfig.java`: 32
- `src/main/java/in/apnidukan/config/EtagConfig.java`: 10
- `src/main/java/in/apnidukan/files/domain/FilePurpose.java`: 7, 11, 15
- `src/main/java/in/apnidukan/files/service/FileRefService.java`: 30
- `src/main/java/in/apnidukan/files/service/FileService.java`: 269
- `src/main/java/in/apnidukan/helpdesk/api/TicketAdminController.java`: 29
- `src/main/java/in/apnidukan/helpdesk/service/SupportAccountDeletion.java`: 32, 308
- `src/main/java/in/apnidukan/helpdesk/service/TicketService.java`: 53
- `src/main/java/in/apnidukan/leads/api/AdminLeadsController.java`: 31, 100
- `src/main/java/in/apnidukan/leads/repo/LeadStore.java`: 23, 400
- `src/main/java/in/apnidukan/leads/service/LeadService.java`: 40-41, 44-45, 48, 78, 688, 764, 816, 981, 1012, 1064
- `src/main/java/in/apnidukan/salon/api/SalonSupportController.java`: 20, 22
- `src/main/java/in/apnidukan/salon/service/SalonFactsService.java`: 12
- `src/main/java/in/apnidukan/salon/service/SalonShopChanges.java`: 40
- `src/main/java/in/apnidukan/salon/service/SalonSupportService.java`: 128, 264
- `src/main/java/in/apnidukan/shops/api/AddressRequestView.java`: 8, 10-12
- `src/main/java/in/apnidukan/shops/api/AdminShopDetail.java`: 8, 14, 22, 41, 46, 49, 87, 122, 130
- `src/main/java/in/apnidukan/shops/api/AdminShopResponse.java`: 15, 25, 28-30, 32
- `src/main/java/in/apnidukan/shops/api/ShopAdminController.java`: 10, 36, 64, 124, 134, 156, 165, 167, 210, 280-281, 290-291, 315, 325
- `src/main/java/in/apnidukan/shops/api/ShopController.java`: 228, 272
- `src/main/java/in/apnidukan/shops/api/ShopRequests.java`: 46, 118, 129
- `src/main/java/in/apnidukan/shops/api/ShopResponse.java`: 20-22, 37, 43, 46-47
- `src/main/java/in/apnidukan/shops/domain/RegistrationDocType.java`: 21
- `src/main/java/in/apnidukan/shops/domain/ReviewGroup.java`: 4, 6, 25
- `src/main/java/in/apnidukan/shops/domain/ReviewReason.java`: 4
- `src/main/java/in/apnidukan/shops/domain/Shop.java`: 81, 85, 89, 98, 159, 167, 173, 178-179, 186, 287, 338, 343, 349, 356, 358, 377, 387, 402, 427-428, 434, 436, 445, 453, 471, 480-481, 489-490, 493-494, 504, 511, 519
- `src/main/java/in/apnidukan/shops/domain/ShopEventType.java`: 20
- `src/main/java/in/apnidukan/shops/domain/ShopStatus.java`: 4, 9
- `src/main/java/in/apnidukan/shops/domain/VisitIssue.java`: 3-4
- `src/main/java/in/apnidukan/shops/repo/AddressRequestStore.java`: 68
- `src/main/java/in/apnidukan/shops/repo/LicenceCheckStore.java`: 17
- `src/main/java/in/apnidukan/shops/repo/ShopAssignmentStore.java`: 16, 27, 29, 36, 61, 68, 72, 78, 82, 86-87, 89, 172, 217
- `src/main/java/in/apnidukan/shops/repo/ShopReviewStore.java`: 7, 30, 40, 45, 70, 101, 109, 202, 223, 230, 248, 267, 273, 311, 341
- `src/main/java/in/apnidukan/shops/service/AddressLocator.java`: 36
- `src/main/java/in/apnidukan/shops/service/AddressRequestService.java`: 28, 30, 33, 56-57, 87, 120, 125, 134
- `src/main/java/in/apnidukan/shops/service/DashboardCounts.java`: 25
- `src/main/java/in/apnidukan/shops/service/LicenceCheckJob.java`: 312
- `src/main/java/in/apnidukan/shops/service/LicenceRules.java`: 20
- `src/main/java/in/apnidukan/shops/service/PincodeStates.java`: 9
- `src/main/java/in/apnidukan/shops/service/PlanChanges.java`: 1230
- `src/main/java/in/apnidukan/shops/service/PlaySubscriptions.java`: 122
- `src/main/java/in/apnidukan/shops/service/ShopAdminService.java`: 32, 60, 62, 65, 123, 130-131, 136, 145, 216, 288-289, 295, 336, 342, 382, 385, 443, 466, 490, 496, 506, 508, 524, 529, 536, 548, 556-557, 565-566, 568-569, 580, 590, 596, 603, 630, 646, 658, 663, 665, 682, 697-698, 705-706, 761, 879, 910, 930, 951
- `src/main/java/in/apnidukan/shops/service/ShopAssignments.java`: 27, 33, 175, 177, 191, 194, 203-204, 216, 235, 244, 252, 268, 290-293, 324, 342
- `src/main/java/in/apnidukan/shops/service/ShopInvitesService.java`: 324
- `src/main/java/in/apnidukan/shops/service/ShopOwnershipService.java`: 59, 85, 87, 90, 455
- `src/main/java/in/apnidukan/shops/service/ShopProfileFacts.java`: 45
- `src/main/java/in/apnidukan/shops/service/ShopService.java`: 207, 215, 252, 277, 295, 377, 430, 442, 455, 477, 495, 520, 528, 530, 542, 567, 673, 678, 736, 772, 777
- `src/main/java/in/apnidukan/shops/service/SubscriptionService.java`: 1588
- `src/main/resources/notices/en.properties`: 100, 104, 108, 110, 112, 114, 118, 128
- `src/main/resources/notices/hi.properties`: 92
- `src/main/resources/notices/kn.properties`: 92
- `src/main/resources/notices/mr.properties`: 92
- `src/main/resources/notices/ta.properties`: 92
- `src/main/resources/notices/te.properties`: 92
- Tests: `http/README.md`: 16; `src/test/java/in/apnidukan/admin/AdminIntegrationTest.java`: 50, 108, 129, 158, 373, 690, 694-695, 699, 731, 741, 744, 761, 780, 812, 817, 830, 851, 864, 934, 949-950, 964, 1032, 1046-1047, 1077, 1098-1099, 1112, 1138, 1164, 1186, 1212, 1239, 1279, 1295, 1300, 1324, 1346, 1353, 1371-1372, 1452, 1455; `src/test/java/in/apnidukan/admin/FieldAgentIntegrationTest.java`: 47-49, 54-55, 112, 121, 126, 226, 231, 496, 506, 535, 578, 593, 601, 606, 622, 624, 675, 687, 699, 729, 802, 814, 821, 823, 851, 856, 859, 862, 895, 943, 948, 950, 959, 970, 986, 1051, 1054; `src/test/java/in/apnidukan/analytics/AnalyticsIntegrationTest.java`: 96; `src/test/java/in/apnidukan/appupdates/AppReleasesIntegrationTest.java`: 81; `src/test/java/in/apnidukan/auth/AuthIntegrationTest.java`: 1178; `src/test/java/in/apnidukan/auth/service/ReleasableEmailTest.java`: 40; `src/test/java/in/apnidukan/config/MigrationUpgradeIntegrationTest.java`: 92, 114, 120, 259; `src/test/java/in/apnidukan/files/SalonVideoIntegrationTest.java`: 162, 212, 506; `src/test/java/in/apnidukan/helpdesk/HelpdeskIntegrationTest.java`: 144-145, 397, 904, 916, 1905, 2320; `src/test/java/in/apnidukan/helpdesk/SupportAccountDeletionIntegrationTest.java`: 191-193, 197-198, 229; `src/test/java/in/apnidukan/leads/LeadsIntegrationTest.java`: 246, 248, 257, 265, 444, 467, 564, 674, 830, 983, 998; `src/test/java/in/apnidukan/leads/service/LeadChecksRedisDownTest.java`: 50; `src/test/java/in/apnidukan/notifications/LanguagesIntegrationTest.java`: 47, 155-156, 210, 233, 254, 271, 306, 325, 344, 369-370; `src/test/java/in/apnidukan/salon/SalonBookingIntegrationTest.java`: 1214, 1249, 1251, 1256, 1267, 1309, 1316, 1332, 1344, 1355, 1723-1724, 1933, 1945, 2502, 2505, 2783; `src/test/java/in/apnidukan/salon/SalonCustomersIntegrationTest.java`: 306-309; `src/test/java/in/apnidukan/salon/SalonDashboardIntegrationTest.java`: 190-193, 302-303; `src/test/java/in/apnidukan/salon/SalonVisitsIntegrationTest.java`: 133, 226, 256, 272, 748, 751; `src/test/java/in/apnidukan/salon/WalkInWhatsAppIntegrationTest.java`: 1715-1719; `src/test/java/in/apnidukan/salon/service/SalonScaleIntegrationTest.java`: 1350, 1352, 1667, 1670, 1781; `src/test/java/in/apnidukan/shops/InAppSubscriptionIntegrationTest.java`: 267; `src/test/java/in/apnidukan/shops/LicenceAiAlertsIntegrationTest.java`: 103, 126, 161; `src/test/java/in/apnidukan/shops/LicenceCheckIntegrationTest.java`: 52, 294, 306; `src/test/java/in/apnidukan/shops/PlanChangeIntegrationTest.java`: 942, 1998; `src/test/java/in/apnidukan/shops/PlanLaunchNoticeIntegrationTest.java`: 137; `src/test/java/in/apnidukan/shops/ShopIntegrationTest.java`: 394, 549, 553; `src/test/java/in/apnidukan/shops/ShopOwnershipIntegrationTest.java`: 209, 503; `src/test/java/in/apnidukan/shops/SubscriptionIntegrationTest.java`: 348, 614, 616, 674, 722, 1747, 1968; `src/test/java/in/apnidukan/shops/domain/ShopRecheckTest.java`: 65; `src/test/java/in/apnidukan/shops/service/LicenceRemovalTextTest.java`: 16; `src/test/java/in/apnidukan/support/TestData.java`: 67, 116

**apni-dukan-partner**

- `README.md`: 18, 262, 265-266, 270-271, 297, 807, 1604, 1741, 1757, 1969, 1973, 2043, 2047, 2059-2061, 2152, 2177, 2180, 2395
- `src/api/shop.ts`: 141
- `src/api/types.ts`: 83, 102, 105, 113, 131, 136-137, 158, 165, 167, 172, 756
- `src/app/App.tsx`: 175
- `src/app/Shell.tsx`: 96, 103
- `src/app/guards.tsx`: 88, 93, 146
- `src/features/auth/NameStep.tsx`: 11
- `src/features/day/Today.tsx`: 116, 252
- `src/features/guide/setupSteps.ts`: 54
- `src/features/legal/Terms.tsx`: 30
- `src/features/share/link.ts`: 26
- `src/features/shop/AddressRequest.tsx`: 14, 79, 81
- `src/features/shop/Home.tsx`: 34, 49, 57, 67, 83, 88
- `src/features/shop/InviteOffers.tsx`: 45
- `src/features/shop/RecheckWaiting.tsx`: 9
- `src/features/shop/Register.tsx`: 275, 283, 298, 573, 874, 879, 913, 1233, 1243, 1436
- `src/features/shop/RegistrationDoc.tsx`: 81, 240
- `src/features/shop/TeamReasons.tsx`: 4, 28, 74, 94
- `src/i18n/en/about.json`: 9, 12
- `src/i18n/en/app.json`: 15-16
- `src/i18n/en/auth.json`: 35
- `src/i18n/en/howto.json`: 50, 52, 58, 74, 78, 80-81
- `src/i18n/en/plans.json`: 27
- `src/i18n/en/profile.json`: 17, 26-27
- `src/i18n/en/register.json`: 39-40, 112-113, 125-126, 130-133, 155-156, 159, 173-174, 176, 213, 215, 224, 229-230
- `src/i18n/en/server.json`: 97, 108, 208, 211
- `src/i18n/en/shop.json`: 5-6, 15, 22, 82-85, 113-114, 147, 196
- `src/i18n/en/subscription.json`: 5, 34, 55
- `src/i18n/hi/register.json`: 155-156, 159
- `src/i18n/hi/server.json`: 97, 108, 208, 211
- `src/i18n/kn/register.json`: 155-156, 159
- `src/i18n/kn/server.json`: 97, 108, 208, 211
- `src/i18n/mr/register.json`: 155-156, 159
- `src/i18n/mr/server.json`: 97, 108, 208, 211
- `src/i18n/ta/register.json`: 155-156, 159
- `src/i18n/ta/server.json`: 97, 108, 208, 211
- `src/i18n/te/register.json`: 155-156, 159
- `src/i18n/te/server.json`: 97, 108, 208, 211
- `src/lib/messageLinks.ts`: 10
- `src/lib/salonVideo.ts`: 208
- Tests: `e2e/edit-code.spec.ts`: 76, 88, 92, 94, 102, 104, 110, 116-117, 124-125; `e2e/gate.spec.ts`: 23, 28; `e2e/guide.spec.ts`: 127; `e2e/language-account.spec.ts`: 70; `e2e/language-fixes.spec.ts`: 104, 113; `e2e/mockApi.ts`: 55, 74, 651, 710, 719, 790-791, 1036, 1841, 2020, 3080, 3120, 3136; `e2e/never-stuck.spec.ts`: 151; `e2e/ownership.spec.ts`: 14, 203; `e2e/register.spec.ts`: 157, 161, 269, 274, 299, 304, 320, 325, 340, 371; `e2e/salon-details.spec.ts`: 40, 69, 78; `e2e/share.spec.ts`: 90, 92; `src/features/day/Today.guide.test.tsx`: 272; `src/features/guide/setupSteps.test.ts`: 94, 110; `src/features/help/NeedHelp.test.tsx`: 149; `src/features/help/help.test.tsx`: 168, 173-174, 183; `src/features/legal/legal.test.tsx`: 56; `src/features/share/share.test.tsx`: 107, 268; `src/features/shop/TeamReasons.test.tsx`: 12; `src/features/subscription/Subscription.test.tsx`: 120; `src/partner.test.ts`: 212; `src/registration.test.ts`: 158

**apni-dukan-customer**

- `README.md`: 9, 1476, 1489
- `src/i18n/en/server.json`: 97, 108, 208, 211
- `src/i18n/hi/server.json`: 97, 108, 208, 211
- `src/i18n/kn/server.json`: 97, 108, 208, 211
- `src/i18n/mr/server.json`: 97, 108, 208, 211
- `src/i18n/ta/server.json`: 97, 108, 208, 211
- `src/i18n/te/server.json`: 97, 108, 208, 211

**apni-dukan-admin**

- `README.md`: 3, 5, 7, 11, 79, 95-96, 116, 120, 125, 552, 569, 571, 580, 656, 663, 677, 731, 791, 869, 876, 887, 894, 939-940, 942, 948, 953, 956, 975, 988, 1061
- `index.html`: 11
- `src/api/admin.ts`: 104, 172, 177, 493
- `src/api/errors.ts`: 55, 86
- `src/api/leads.ts`: 8
- `src/api/types.ts`: 2, 7, 10, 64, 73, 107, 110, 112, 115, 121, 131, 203, 231, 301, 336, 502, 1268, 1622, 1669, 1673
- `src/app/App.tsx`: 37, 59
- `src/app/guards.tsx`: 84, 120-121, 127
- `src/components/PincodeInput.tsx`: 6
- `src/features/analytics/common.tsx`: 31
- `src/features/auth/NameStep.tsx`: 9
- `src/features/leads/LeadSheet.tsx`: 68, 187, 344, 347, 506
- `src/features/leads/LiveStatus.tsx`: 15
- `src/features/more/More.tsx`: 16
- `src/features/shops/AddressSection.tsx`: 199
- `src/features/shops/AssignSheet.tsx`: 9-10, 29, 45, 76, 78, 80, 85
- `src/features/shops/ShopDetail.tsx`: 38, 58, 242, 245, 247, 353, 540
- `src/features/shops/ShopList.tsx`: 15, 27, 143, 228, 230
- `src/features/team/MemberForm.tsx`: 105, 129-130, 309, 311, 315
- `src/features/team/Team.tsx`: 22, 100, 148, 203, 391, 449, 452, 476, 483, 498, 500
- `src/lib/labels.ts`: 7, 46, 55, 84, 178, 193, 261-262
- `src/lib/pincodes.ts`: 1
- `src/lib/roles.ts`: 35
- `src/lib/rules.ts`: 16, 18, 21, 32, 34, 38
- Tests: `e2e/address.spec.ts`: 119, 142; `e2e/analytics.spec.ts`: 177; `e2e/brand.spec.ts`: 61; `e2e/detail.spec.ts`: 277, 403, 497, 510, 658, 724, 760; `e2e/fieldagent.spec.ts`: 6, 19, 37, 41, 52, 65, 72, 77, 91, 98, 122, 125, 131, 139, 142; `e2e/helpers.ts`: 85; `e2e/leads.spec.ts`: 25, 34, 78, 85, 128, 145, 147, 234, 260, 516; `e2e/mockApi.ts`: 18, 31-32, 146, 157, 462, 573, 580, 619, 630, 652, 707, 729, 976, 991, 1617, 1659, 1718, 1725, 1727, 1736, 1910, 1940, 1977, 1984, 1991, 2033, 2035-2036, 2038, 2063, 2105, 2316, 2633, 2813, 2818-2820, 3019, 3050, 3097, 3416, 3431-3432, 3481; `e2e/reachability.spec.ts`: 5-7, 12; `e2e/releases.spec.ts`: 74; `e2e/signin.spec.ts`: 258; `e2e/super.spec.ts`: 4, 54, 63, 74, 145, 475, 481, 498, 504; `e2e/walkInNumber.spec.ts`: 145; `src/features/leads/liveUpdates.test.ts`: 19; `src/features/leads/logic.test.ts`: 44, 54; `src/lib/lib.test.ts`: 144, 151, 156-158, 321-322

**clozest-websites**

- `customer/index.html`: 943, 959, 1030
- `partner/index.html`: 1037, 1222, 1224, 1237, 1257, 1280
- `partner/subscription.html`: 525
- `partner/terms.html`: 523
- Tests: `scripts/content-baseline.json`: 845, 1026-1027, 4783, 5180, 5514-5515, 5788, 8246, 8294, 8360, 9946, 10268-10273


### Email to support makes a ticket

**apni-dukan-backend**

- `.github/workflows/ci.yml`: 82
- `README.md`: 2539, 2561, 3323-3324, 3375, 3389, 3402, 3423, 3452, 3469, 3775, 3785, 3798, 3895, 3911, 3913, 3925, 3940, 3942-3944
- `src/main/java/in/apnidukan/auth/notify/EmailSender.java`: 9
- `src/main/java/in/apnidukan/common/security/SecurityConfig.java`: 29, 60-61
- `src/main/java/in/apnidukan/common/web/RequestSizeLimitFilter.java`: 21, 36
- `src/main/java/in/apnidukan/helpdesk/api/InboundEmailController.java`: 3, 16, 18, 24, 29, 32
- `src/main/java/in/apnidukan/helpdesk/domain/TicketSource.java`: 5
- `src/main/java/in/apnidukan/helpdesk/repo/TicketStore.java`: 31, 37, 97, 116, 668, 671, 722, 1041, 1055, 1127, 1138, 1140, 1156, 1181, 1190
- `src/main/java/in/apnidukan/helpdesk/service/InboundEmail.java`: 40, 68, 89, 173, 182
- `src/main/java/in/apnidukan/helpdesk/service/InboundMail.java`: 31, 39, 44, 52, 56, 61, 76, 78, 90, 96
- `src/main/java/in/apnidukan/helpdesk/service/InboundSignature.java`: 33
- `src/main/java/in/apnidukan/helpdesk/service/TicketEmails.java`: 17, 46, 99-100
- `src/main/java/in/apnidukan/helpdesk/service/TicketService.java`: 44, 48, 164, 194, 197, 200, 275, 293, 2141
- `src/main/java/in/apnidukan/notifications/service/PushConfig.java`: 28
- `src/main/java/in/apnidukan/notifications/service/WebPushCrypto.java`: 108
- `src/main/java/in/apnidukan/notifications/service/WebPushSender.java`: 47
- `src/main/java/in/apnidukan/shops/service/ShopOwnershipService.java`: 393
- `src/main/java/in/apnidukan/shops/service/ShopService.java`: 135
- `src/main/resources/application.properties`: 376, 464-465, 468
- `src/main/resources/db/migration/V46__helpdesk.sql`: 14, 25, 44
- `src/main/resources/notices/en.properties`: 213, 216-217, 222, 230-231
- `support-email-worker/worker.js`: 1, 13
- Tests: `src/test/java/in/apnidukan/auth/notify/ResendEmailSenderTest.java`: 77-79, 81; `src/test/java/in/apnidukan/common/web/EdgeSecretFilterTest.java`: 126; `src/test/java/in/apnidukan/helpdesk/HelpdeskIntegrationTest.java`: 55, 292, 336, 350, 372, 767, 959, 996, 1519, 1789, 1807, 1942, 2369, 2695, 2893, 2906; `src/test/java/in/apnidukan/helpdesk/SupportAccountDeletionIntegrationTest.java`: 223; `src/test/java/in/apnidukan/helpdesk/WhatsAppIntegrationTest.java`: 330, 1215, 1479; `src/test/java/in/apnidukan/helpdesk/service/InboundEmailTest.java`: 9, 11-12, 17, 46, 61, 69, 75, 99-101, 103, 108, 121-124, 126, 129, 140, 147, 149, 161; `src/test/java/in/apnidukan/helpdesk/service/TicketEmailsTest.java`: 48, 55, 66, 75, 78; `support-email-worker/worker.test.mjs`: 7

**apni-dukan-partner**

- `README.md`: 34, 2022, 2025
- `src/i18n/en/about.json`: 39
- `src/i18n/en/help.json`: 13, 52, 109, 182-183, 186
- `src/i18n/en/profile.json`: 40-41
- `src/i18n/hi/help.json`: 182-183
- `src/i18n/kn/help.json`: 182-183
- `src/i18n/mr/help.json`: 182-183
- `src/i18n/ta/help.json`: 182-183
- `src/i18n/te/help.json`: 182-183
- `src/lib/config.ts`: 5

**apni-dukan-customer**

- `README.md`: 26, 1337, 1380, 1383
- `src/features/auth/EmailStep.tsx`: 89
- `src/features/help/NeedHelp.tsx`: 35
- `src/i18n/en/auth.json`: 63
- `src/i18n/en/help.json`: 14, 101
- `src/i18n/en/legal.json`: 34
- `src/i18n/en/profile.json`: 15
- `src/i18n/hi/auth.json`: 63
- `src/i18n/kn/auth.json`: 63
- `src/i18n/mr/auth.json`: 63
- `src/i18n/ta/auth.json`: 63
- `src/i18n/te/auth.json`: 57
- `src/lib/config.ts`: 5

**apni-dukan-admin**

- `README.md`: 458, 484, 492, 815, 855
- `src/api/types.ts`: 822
- `src/features/tickets/NewFromEmail.tsx`: 90, 277
- `src/features/tickets/TicketDetail.tsx`: 510
- Tests: `e2e/fromEmail.spec.ts`: 80; `e2e/mockApi.ts`: 63, 1208, 3406; `e2e/tickets.spec.ts`: 45, 68, 293

**clozest-websites**

- `customer/contact.html`: 524
- `customer/delete-account.html`: 524
- `customer/index.html`: 1043
- `customer/privacy.html`: 524
- `partner/contact.html`: 523
- `partner/delete-account.html`: 523
- `partner/index.html`: 1296
- `partner/privacy.html`: 523
- `partner/refunds.html`: 523
- Tests: `scripts/content-baseline.json`: 191-203, 373-378, 501-512, 694-705, 1077, 2279, 2739-2744, 3485, 3488-3499, 3703-3708, 3839-3850, 4064-4075, 6019, 8325, 9172-9177, 9736-9741


### WhatsApp to support makes a ticket

**apni-dukan-backend**

- `README.md`: 1660, 3534, 3546, 3555, 3670, 3731
- `src/main/java/in/apnidukan/common/security/SecurityConfig.java`: 63, 75
- `src/main/java/in/apnidukan/helpdesk/api/WhatsAppWebhookController.java`: 3-5, 20, 29, 31-33, 35, 51
- `src/main/java/in/apnidukan/helpdesk/domain/TicketSource.java`: 6
- `src/main/java/in/apnidukan/helpdesk/service/CloudApiWhatsApp.java`: 37, 47, 52, 57
- `src/main/java/in/apnidukan/helpdesk/service/ClozestTemplates.java`: 15, 23, 27
- `src/main/java/in/apnidukan/helpdesk/service/HelpdeskAccountDeletion.java`: 36, 39
- `src/main/java/in/apnidukan/helpdesk/service/TicketService.java`: 103, 115, 697, 710, 717, 774, 788, 879, 881, 1009
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppInbox.java`: 44, 55, 57, 89, 102-103, 323
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppProvider.java`: 7
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppSendJob.java`: 83, 92
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppSettings.java`: 21, 33, 59, 120, 123, 135
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppWebhook.java`: 39, 45, 47, 52, 56, 74, 135
- `src/main/resources/application.properties`: 478
- `src/main/resources/db/migration/V106__whatsapp_tickets.sql`: 5, 33
- Tests: `src/test/java/in/apnidukan/helpdesk/HelpdeskIntegrationTest.java`: 9, 654, 656, 673, 2329; `src/test/java/in/apnidukan/helpdesk/WhatsAppIntegrationTest.java`: 8, 176, 179, 640, 876; `src/test/java/in/apnidukan/helpdesk/service/ClaimedRowsTest.java`: 91, 138-140; `src/test/java/in/apnidukan/helpdesk/service/CloudApiWhatsAppTest.java`: 33, 43, 56, 60, 72, 93, 104, 129, 143, 153, 181-182, 185, 234, 303-305, 309, 311; `src/test/java/in/apnidukan/helpdesk/service/WhatsAppWebhookTest.java`: 18, 26, 28, 33, 37-38, 42, 47, 57, 73, 86, 94, 114, 125-126, 156-157, 182, 184; `src/test/java/in/apnidukan/salon/WalkInWhatsAppIntegrationTest.java`: 1065, 1079, 1809

**apni-dukan-admin**

- `README.md`: 535
- Tests: `e2e/mockApi.ts`: 3192, 3239


### Walk-in WhatsApp messages

**apni-dukan-backend**

- `README.md`: 1640, 1642, 1645, 1652, 1655-1656, 1927, 3602-3603, 3728, 3739, 4226, 4586, 5129, 5132
- `src/main/java/in/apnidukan/common/context/ShopDirectory.java`: 17
- `src/main/java/in/apnidukan/common/context/WalkInWhatsAppLive.java`: 10
- `src/main/java/in/apnidukan/common/notify/WhatsAppTemplates.java`: 8
- `src/main/java/in/apnidukan/helpdesk/service/ClozestTemplates.java`: 20, 27
- `src/main/java/in/apnidukan/helpdesk/service/TicketService.java`: 2750
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppSendJob.java`: 36, 307-308, 324
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppSettings.java`: 230
- `src/main/java/in/apnidukan/salon/api/AdminSystemController.java`: 3, 16, 18
- `src/main/java/in/apnidukan/salon/api/BookingController.java`: 86
- `src/main/java/in/apnidukan/salon/api/BookingRequests.java`: 86, 100
- `src/main/java/in/apnidukan/salon/api/BookingResponses.java`: 382, 392, 399, 409, 415
- `src/main/java/in/apnidukan/salon/api/SalonWhatsAppController.java`: 5, 72-73
- `src/main/java/in/apnidukan/salon/repo/CustomerStore.java`: 443-445, 456, 476, 537
- `src/main/java/in/apnidukan/salon/repo/WalkInWhatsAppStore.java`: 24, 28, 151
- `src/main/java/in/apnidukan/salon/service/BirthdayJob.java`: 12, 35, 54, 64, 92
- `src/main/java/in/apnidukan/salon/service/BookingService.java`: 915
- `src/main/java/in/apnidukan/salon/service/SalonDashboard.java`: 112, 146
- `src/main/java/in/apnidukan/salon/service/SalonDayService.java`: 187, 198, 620-621, 623, 628, 1525, 1538
- `src/main/java/in/apnidukan/salon/service/SalonShopChanges.java`: 58, 66
- `src/main/java/in/apnidukan/salon/service/SalonSupportService.java`: 44, 64
- `src/main/java/in/apnidukan/salon/service/SalonWhatsApp.java`: 17, 28, 34, 104, 185
- `src/main/java/in/apnidukan/salon/service/WalkInRetentionJob.java`: 9, 66, 73
- `src/main/java/in/apnidukan/salon/service/WalkInWhatsApp.java`: 18-19, 62, 64, 97, 111, 153, 177-178, 182, 184, 227, 351-352, 379, 471-472, 556
- `src/main/resources/application.properties`: 505-506, 516
- `src/main/resources/db/migration/V123__grow_pro_features.sql`: 14, 18, 65, 71
- `src/main/resources/db/migration/V124__validate_walk_in_words.sql`: 6
- `src/main/resources/db/migration/V192__whatsapp_answer_day_index.sql`: 6
- Tests: `src/test/java/in/apnidukan/analytics/AnalyticsIntegrationTest.java`: 257-258, 260; `src/test/java/in/apnidukan/helpdesk/WhatsAppIntegrationTest.java`: 1072; `src/test/java/in/apnidukan/helpdesk/service/ClozestTemplatesTest.java`: 12, 17, 22, 26; `src/test/java/in/apnidukan/salon/LoyaltyIntegrationTest.java`: 185; `src/test/java/in/apnidukan/salon/SalonBookingIntegrationTest.java`: 1080, 2126, 2132, 2134; `src/test/java/in/apnidukan/salon/SalonCustomersIntegrationTest.java`: 426, 468, 550, 562, 570, 607, 633; `src/test/java/in/apnidukan/salon/WalkInWhatsAppIntegrationTest.java`: 10, 56-57, 143-144, 195, 198, 212, 215, 223, 226, 231, 245, 249, 255, 260, 266, 273, 276, 278, 285, 315, 330, 357, 361, 398, 423, 503, 508, 612, 634-635, 652, 661-662, 670, 679, 690, 695, 697, 711, 713, 716, 727, 731, 734, 752, 781, 794, 806, 833, 838, 938, 968, 984, 1000, 1033, 1051, 1054, 1108, 1130, 1139, 1164, 1175, 1185, 1200-1201, 1277, 1279, 1282, 1287, 1325, 1356, 1624, 1794, 1825; `src/test/java/in/apnidukan/salon/repo/DueQueryIntegrationTest.java`: 316; `src/test/java/in/apnidukan/salon/service/SalonDashboardTest.java`: 433, 444, 446; `src/test/java/in/apnidukan/salon/service/SalonScaleIntegrationTest.java`: 1223; `src/test/java/in/apnidukan/salon/service/SalonSupportServiceTest.java`: 14, 45; `src/test/java/in/apnidukan/shops/PlanChangeIntegrationTest.java`: 376, 380, 382, 442; `src/test/java/in/apnidukan/shops/SubscriptionIntegrationTest.java`: 1617

**apni-dukan-partner**

- `README.md`: 875, 926, 929, 944-945, 947, 949, 1229
- `src/api/salon.ts`: 270, 306-307, 321
- `src/api/types.ts`: 531
- `src/api/whatsapp.ts`: 10-11, 51, 120
- `src/features/day/Today.tsx`: 119-120, 260-261
- `src/features/day/WalkIn.tsx`: 22, 194, 208, 444
- `src/features/day/WalkInWhatsApp.tsx`: 2, 45, 51, 63, 126
- `src/features/kirana/Products.tsx`: 266, 318
- `src/features/kirana/Setup.tsx`: 241, 428, 681
- `src/features/shop/KiranaRegister.tsx`: 289, 296, 307, 314, 353, 374-377
- `src/features/shop/Register.tsx`: 1301, 1308, 1320, 1326
- `src/i18n/en/day.json`: 318-319, 330, 340
- `src/i18n/hi/day.json`: 318-319, 330, 340
- `src/i18n/kn/day.json`: 318-319, 330, 340
- `src/i18n/mr/day.json`: 318-319, 330, 340
- `src/i18n/ta/day.json`: 318-319, 330, 340
- `src/i18n/te/day.json`: 318-319, 330, 340
- Tests: `e2e/brand.spec.ts`: 61; `e2e/customers.spec.ts`: 339; `e2e/grow-pro-a.spec.ts`: 68, 87, 94, 141, 563, 577, 588, 595; `e2e/growPro/walkInsMock.ts`: 5, 9, 30, 112, 118, 130, 175; `e2e/help-everywhere.spec.ts`: 59, 257, 269, 288, 299; `e2e/kirana-register.spec.ts`: 171; `e2e/kirana-setup.spec.ts`: 391, 393-394; `e2e/mockApi.ts`: 1212-1213, 2898, 2933; `e2e/never-stuck.spec.ts`: 41, 257; `e2e/paging.spec.ts`: 351; `e2e/register.spec.ts`: 165; `e2e/salon-details.spec.ts`: 105; `src/components/ArrivedNote.test.tsx`: 29; `src/features/day/WalkInWhatsApp.test.tsx`: 8, 18-19, 81, 87, 93, 96, 99, 101, 103, 105, 107, 128; `src/features/help/NeedHelp.test.tsx`: 60, 71, 79, 119, 124, 197, 207, 217, 230, 272; `src/features/help/help.test.tsx`: 64, 252, 258, 264, 275, 283; `src/features/share/share.test.tsx`: 284; `src/sw.test.ts`: 152, 156

**apni-dukan-customer**

- `README.md`: 578, 588, 770, 840
- `android/app/src/main/java/com/clozest/customer/InstallReferrerPlugin.java`: 15
- `android/app/src/main/java/com/clozest/customer/ReferrerCode.java`: 8
- `src/api/salons.ts`: 104
- `src/app/NativeBridge.tsx`: 25
- `src/app/guards.tsx`: 83
- `src/lib/fromSalon.ts`: 6, 50
- Tests: `e2e/from-salon.spec.ts`: 6; `src/app/NativeBridge.test.tsx`: 79, 95, 103, 108; `src/lib/fromSalon.test.ts`: 66, 68-73

**apni-dukan-admin**

- `src/api/admin.ts`: 146, 404, 598-599
- `src/components/WalkInWhatsAppStatus.tsx`: 1, 4, 16-17, 19
- `src/features/more/More.tsx`: 12, 43
- `src/features/shops/WalkInNumberSection.tsx`: 5, 21
- `src/features/tickets/CallbacksWaiting.tsx`: 9, 141
- `src/features/tickets/WalkInNumbers.tsx`: 7, 111
- `src/features/tickets/labels.ts`: 52
- Tests: `e2e/analytics.spec.ts`: 126; `e2e/mockApi.ts`: 62, 390, 982, 984; `e2e/walkInWhatsApp.spec.ts`: 26, 33; `src/features/tickets/accountDeletion.test.ts`: 147-151

**clozest-websites**

- `customer/index.html`: 1078


### Plan texts, prices and WhatsApp limits

**apni-dukan-backend**

- `README.md`: 1655, 1659, 1746, 2038, 2052, 2076-2078, 2861, 3078, 3580, 3730, 4599
- `src/main/java/in/apnidukan/common/context/SalonPlanSource.java`: 22
- `src/main/java/in/apnidukan/helpdesk/service/CallbackService.java`: 160, 166, 259
- `src/main/java/in/apnidukan/helpdesk/service/WhatsAppSettings.java`: 75
- `src/main/java/in/apnidukan/salon/repo/SalonPlanStore.java`: 45, 47
- `src/main/java/in/apnidukan/salon/service/Loyalty.java`: 226, 305, 606
- `src/main/java/in/apnidukan/salon/service/OfferResults.java`: 76, 99
- `src/main/java/in/apnidukan/salon/service/SalonFeatures.java`: 22-24, 26, 48, 57, 61
- `src/main/java/in/apnidukan/salon/service/SalonSummaries.java`: 58
- `src/main/java/in/apnidukan/salon/service/SalonWhatsApp.java`: 162, 218
- `src/main/java/in/apnidukan/shops/domain/Plan.java`: 21-22, 26, 32, 34, 36, 47-48
- `src/main/java/in/apnidukan/shops/service/PlanCatalog.java`: 116
- `src/main/java/in/apnidukan/shops/service/PlanChanges.java`: 1174
- `src/main/java/in/apnidukan/shops/service/PlanLaunchNoticeJob.java`: 135, 137
- `src/main/java/in/apnidukan/shops/service/PlanRules.java`: 61, 72, 74
- `src/main/java/in/apnidukan/shops/service/ShopAdminService.java`: 434, 449
- `src/main/java/in/apnidukan/shops/service/SubscriptionAdmin.java`: 320
- `src/main/java/in/apnidukan/shops/service/SubscriptionNoticeJob.java`: 142
- `src/main/java/in/apnidukan/shops/service/SubscriptionPlanSource.java`: 29-30
- `src/main/java/in/apnidukan/shops/service/SubscriptionService.java`: 158, 160-161, 168, 172, 917, 1384-1385, 1438-1439, 1442-1443, 1446, 1469, 1473, 1475
- `src/main/resources/application.properties`: 279, 520
- `src/main/resources/db/migration/V121__salon_plan_billing.sql`: 3
- `src/main/resources/notices/en.properties`: 254, 297
- `src/main/resources/notices/hi.properties`: 241, 284
- `src/main/resources/notices/kn.properties`: 241, 284
- `src/main/resources/notices/mr.properties`: 241, 284
- `src/main/resources/notices/ta.properties`: 241, 284
- `src/main/resources/notices/te.properties`: 241, 284
- Tests: `src/test/java/in/apnidukan/PlanCapsTest.java`: 11, 20, 22-24, 27; `src/test/java/in/apnidukan/common/notify/NoticeTextsTest.java`: 67-68; `src/test/java/in/apnidukan/common/notify/PanelNoticeTextsTest.java`: 78, 89-90, 100, 106, 111, 147, 192, 197; `src/test/java/in/apnidukan/helpdesk/PrioritySupportIntegrationTest.java`: 433-434; `src/test/java/in/apnidukan/salon/WalkInWhatsAppIntegrationTest.java`: 357, 361, 387, 1051, 1054; `src/test/java/in/apnidukan/salon/service/SalonFeaturesTest.java`: 59-61; `src/test/java/in/apnidukan/salon/service/SalonScaleIntegrationTest.java`: 1514; `src/test/java/in/apnidukan/shops/InAppSubscriptionIntegrationTest.java`: 706, 722; `src/test/java/in/apnidukan/shops/PlanChangeIntegrationTest.java`: 62, 358, 361, 364-365, 375, 383, 390, 396, 440, 447, 471-472, 478, 1024, 1027, 1068, 1850; `src/test/java/in/apnidukan/shops/PlanLaunchNoticeIntegrationTest.java`: 51-53, 162, 214; `src/test/java/in/apnidukan/shops/SubscriptionIntegrationTest.java`: 342, 365, 374, 421, 603, 1018-1019, 1030, 1410, 1437, 1700, 1706; `src/test/java/in/apnidukan/shops/service/PlanRulesTest.java`: 59, 85-86, 89-90, 92, 94, 96-97

**apni-dukan-partner**

- `README.md`: 163, 459, 852, 861-862, 884, 896, 937-938, 952, 992, 1457, 2340
- `src/api/notifications.ts`: 31
- `src/api/types.ts`: 825, 828-830, 832
- `src/app/guards.tsx`: 6, 121
- `src/features/customers/CustomerDetail.tsx`: 13, 83
- `src/features/day/WalkIn.tsx`: 19, 103
- `src/features/help/NeedOlder.tsx`: 6
- `src/features/legal/Terms.tsx`: 61, 74
- `src/features/loyalty/Loyalty.tsx`: 13, 74
- `src/features/loyalty/LoyaltyOnCard.tsx`: 8, 29
- `src/features/loyalty/counter.tsx`: 6, 23, 83
- `src/features/pro/OfferResult.tsx`: 5, 28
- `src/features/profile/Notifications.tsx`: 11, 172
- `src/features/roster/AskLeaveParts.tsx`: 9, 67
- `src/features/roster/BarbersWeek.tsx`: 15, 29
- `src/features/roster/LeaveRequestsCard.tsx`: 6, 17
- `src/features/roster/rows.ts`: 4, 14
- `src/features/setup/Services.tsx`: 19, 219
- `src/features/setup/SetupHub.tsx`: 11, 28
- `src/features/subscription/PlanParts.tsx`: 16, 40, 43, 94, 130, 184
- `src/features/subscription/SubscriptionPage.tsx`: 605
- `src/features/subscription/features.ts`: 80
- `src/features/subscription/plans.ts`: 6, 36
- `src/i18n/en/plans.json`: 99
- `src/i18n/hi/plans.json`: 99
- `src/i18n/kn/plans.json`: 99
- `src/i18n/mr/plans.json`: 99
- `src/i18n/ta/plans.json`: 99
- `src/i18n/te/plans.json`: 99
- Tests: `e2e/grow-pro-a.spec.ts`: 295-296, 299, 303, 560, 567-568, 573, 580, 583-584, 592, 598; `e2e/growPro/proMock.ts`: 1, 177, 232, 244, 253, 266; `e2e/growPro/rosterMock.ts`: 2, 164, 180, 202, 224; `e2e/growPro/types.ts`: 21, 38; `e2e/growPro/walkInsMock.ts`: 1, 46, 209; `e2e/mockApi.ts`: 962, 983, 992-995, 1483; `e2e/paging.spec.ts`: 358, 375; `e2e/plans.spec.ts`: 36, 50-51, 58, 81, 92, 137, 156, 175, 182, 187, 189-190, 192, 199, 221, 248, 252-253, 255, 259, 269, 331, 334, 343; `e2e/policy-pages.spec.ts`: 52; `e2e/public-pages.spec.ts`: 16; `e2e/subscription.spec.ts`: 24-25, 27, 31, 38, 56-57, 64, 67, 98-99, 102, 104, 117-118, 179, 196, 198, 283-284, 295-296; `e2e/ux-review.spec.ts`: 56, 131; `src/features/legal/legal.test.tsx`: 51, 54, 89, 115-116, 118, 192; `src/features/subscription/Plans.test.tsx`: 148, 151, 191-193, 195-198, 207, 226-229, 236, 302, 307, 322-323, 369, 388, 400, 404, 409, 411, 418, 426, 435, 454, 463, 467, 477, 480, 493, 495, 503-504, 511-512, 541, 553, 566, 574, 584, 598, 607, 619, 634, 651, 666, 677, 679-680, 703, 714, 731, 741, 750-751, 769-770, 776, 782, 785, 791, 796, 803, 806, 811, 822-823; `src/features/subscription/Subscription.test.tsx`: 93, 120, 123, 133-134, 166, 249, 308-310, 313, 329, 342, 356, 384, 388, 394, 416, 435-436, 460, 526-527, 539, 558, 561, 572, 574, 595, 606, 619, 628, 633, 636

**apni-dukan-customer**

- `README.md`: 375, 1557
- `src/api/notifications.ts`: 31
- `src/features/help/NeedOlder.tsx`: 6
- Tests: `e2e/paging.spec.ts`: 185, 201

**apni-dukan-admin**

- `src/features/shops/SubscriptionSection.tsx`: 68
- `src/features/shops/paymentTools.ts`: 56, 164
- `src/features/tickets/shopPlan.ts`: 13, 59, 62
- Tests: `e2e/mockApi.ts`: 113, 1835; `e2e/paymentTools.spec.ts`: 112, 119, 125, 229-230, 236, 240; `e2e/proSupport.spec.ts`: 386, 395, 410; `e2e/subscription.spec.ts`: 23, 34; `src/features/shops/paymentTools.test.ts`: 48, 76, 79, 83; `src/features/shops/plans.test.ts`: 49, 51, 54, 56, 61-62, 64, 82, 87-88, 107; `src/features/tickets/shopPlan.test.ts`: 22, 32, 46, 69, 71, 73, 79, 81, 93, 97, 105, 107, 129, 132-133

**clozest-websites**

- `customer/index.html`: 1037, 1054
- `partner/index.html`: 7, 9, 1035, 1254, 1258, 1280, 1300, 1303
- `partner/refunds.html`: 523
- `partner/subscription.html`: 525
- `partner/terms.html`: 523
- Tests: `scripts/content-baseline.json`: 895, 1269, 1483, 1697, 1911, 2125, 4990, 4997, 5208-5209, 5788, 6456, 6514, 6558, 6568, 6814, 6872, 6916, 6926, 7172, 7230, 7274, 7284, 7530, 7588, 7632, 7642, 7888, 7946, 7990, 8000, 8297-8298, 9584-9589, 9908-9909, 10030, 10071, 10093, 10123, 10256-10261, 10292-10297, 10299-10304, 10368-10373
