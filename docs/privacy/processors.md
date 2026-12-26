# Who processes personal data for Clozest, and their data processing terms

The DPDP Act (section 8(2)) lets a data fiduciary use a data processor only under a valid contract. Each provider
below processes personal data for Clozest; the column on the right says where its data processing terms are and what
to do. Keep a downloaded copy (PDF) of each with the company's records. Checked on 2 Dec 2026: check again when the
company (Clozest Network Private Limited) is registered, and sign under the company's name where a signature is
offered.

| Provider | What it does for us | Its data processing terms | What to do |
|---|---|---|---|
| Railway | Runs the backend and the admin website | Data Processing Addendum: https://railway.com/legal/dpa | Sign it through the "Sign Railway's DPA" form on Railway's compliance page; save the signed PDF |
| Neon | The database | Data Processing Agreement: https://neon.com/dpa (part of its terms) | Download and keep; it can also be signed separately |
| Redis Cloud | Sign-in codes, limits, caches | Data Processing Addendum: https://redis.io/legal/data-processing-addendum-dpa/ (part of the Redis Cloud Agreement) | Download and keep |
| Resend | Emails (codes, support replies) | DPA: https://resend.com/legal/dpa; pre-signed for every account | Download the signed copy from Resend → Documents |
| MSG91 | SMS codes | No public DPA found; privacy policy: https://msg91.com/privacy | Ask MSG91 support for a DPA (they say they sign data-sharing agreements); keep their reply |
| Google (Cloud, Maps, Firebase, Play) | Address search, the way to a salon (the customer's location and the salon's, once they said yes; no name, number or booking), app notifications (Firebase), Play Store billing | Cloud Data Processing Addendum: https://cloud.google.com/terms/data-processing-terms | Accept it in the Google Cloud console (Privacy & Security / Legal); Firebase and Play are covered by Google's terms there |
| Anthropic | Reads trade licences (and kirana documents) with AI | Data Processing Addendum: https://www.anthropic.com/legal/data-processing-addendum (part of the Commercial Terms) | Download and keep |
| Cloudflare | Network protection in front of the API (from the Cloudflare round: every request passes through it, decrypted, with the caller's IP; Cloudflare keeps logs), the websites (Pages), file storage (R2), robot check (Turnstile), support inbox | Customer DPA (Cloudflare's Trust Hub; not checked here) | Find it in Cloudflare's dashboard or trust hub, download and keep |
| Razorpay | Salon subscription payments | Razorpay handles payment data under its own licence (RBI); its privacy policy and terms | Keep a copy of the merchant agreement |
| Meta (WhatsApp) | Support tickets by WhatsApp (only once `WHATSAPP_ENABLED` is on): messages, files and numbers of people who write to the support number pass through Meta's Cloud API (and a BSP, if one is used) | WhatsApp Business Data Processing Terms (accepted with the WhatsApp Business terms; not checked here). A BSP has its own DPA | Download and keep both before switching it on; the apps' privacy pages must name it first (README, "Support tickets on WhatsApp") |
| The company inbox's provider (to confirm: clozestnetwork@gmail.com, a Google account; Google Workspace preferred) | Gets the Email Worker's copy of every email to support@clozest.in (`GMAIL_COPY`): complaints, their names, addresses, phone numbers and attachments; complaints written straight to it are made tickets by hand | To confirm: the provider's data processing terms (Google Workspace's Cloud Data Processing Addendum; a personal Gmail account has none) | Name the provider and the account; prefer a company account with a DPA; download and keep its terms |
| Mapbox | Map search for the leads page (businesses, not customers) | Mapbox's DPA (not checked here) | Optional: it holds no customer data |

The apps' privacy pages list the providers by name; when one is added or removed, change both apps' policy text and
its version (README, "Privacy (DPDP)").
