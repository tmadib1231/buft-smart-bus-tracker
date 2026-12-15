# BUFT Smart Bus Tracker

Live bus tracking for BGMEA University of Fashion & Technology (BUFT) — Android app + web, Firebase sync, Google Maps / OpenStreetMap, Lost & Found, Blood Donation, announcements, Sleeping Mode 8 PM-7 AM.

Latest app: v2.3.39 (versionCode 72)

## Security
Private GPS tracker links, driver seed data, signing keystore, API keys and passwords are intentionally NOT in this repository. See `buft-buses.example.json` for the seed format; real seed stays local / in Firebase admin sync.

## Deployment
GitHub Pages cannot run the existing backend/admin/live sync, so the live app/backend stays on Firebase as-is. This repository holds source code and releases; no redesign.
