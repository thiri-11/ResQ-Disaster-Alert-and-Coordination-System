# ResQ – Disaster Alert and Coordination System

ResQ is a real-time disaster alert and rescue coordination system built for rapid communication between citizens and responders.

The project combines:
- an **Android citizen app** for sending SOS alerts and viewing live incident updates,
- a **Node.js admin dashboard** for monitoring alerts and managing rescue workflows,
- **MQTT-based messaging** for real-time communication,
- **SQLite + Room** for persistence and analytics.

## Overview

ResQ is designed to support fast disaster reporting and coordinated response in a specific region. Citizens can submit SOS requests with their location and incident type, while administrators can monitor incoming alerts, publish emergency notices, update case status, and analyze operational trends.

This repository currently includes:
- `RescueCitizen-android/` – Android client app
- `server.js` – Node.js backend and MQTT bridge
- `public/` – Admin dashboard and analytics UI
- `resq.db` – SQLite database
- `state.json` – persisted server state

## Key Features

### Citizen Android App
- Send SOS alerts by disaster type
- Capture and use current location
- View live admin alerts
- Receive case progress updates
- Show affected places on a map
- Keep local history using Room database
- Trigger notifications/vibration for active incidents

### Admin Dashboard
- Monitor live incoming SOS alerts
- View recent alerts and case updates
- Publish or clear current emergency alerts
- Mark cases as `IN_PROGRESS` or `RESOLVED`
- Display affected-region map
- Track alert counts over the last 24 hours

### Analytics Dashboard
- KPI summary for total alerts, active cases, resolved cases, and average response time
- Alerts-over-time chart
- Disaster type breakdown
- Response SLA metrics
- Resolved severity distribution
- Recent case activity table
- Time-range switching for last 24 hours, 7 days, and 30 days

## Architecture

### Tech Stack

**Android app**
- Kotlin
- Android SDK / Android Studio
- Google Play Services Location
- Paho MQTT
- OSMDroid
- Room Database
- Material Components

**Backend / dashboard**
- Node.js
- Express
- Socket.IO
- MQTT
- better-sqlite3
- HTML / JavaScript frontend
- Chart.js
- Leaflet / OpenStreetMap

### Data Flow

1. A citizen sends an SOS alert from the Android app.
2. The alert is published to a region-specific MQTT topic.
3. The Node.js server subscribes to that topic and stores the event in SQLite.
4. The admin dashboard receives updates in real time through Socket.IO.
5. Admins can publish emergency alerts and update case status.
6. Updated case status and affected-place data are broadcast back through MQTT.
7. The Android app receives live updates and refreshes the map, alerts, and notification state.
8. Analytics endpoints read from SQLite to generate KPIs and charts.

## Repository Structure

```text
.
├── RescueCitizen-android/        # Android citizen application
├── public/                       # Admin dashboard frontend
│   ├── index.html                # Main admin dashboard
│   ├── app.js                    # Live dashboard logic
│   ├── analytics.html            # Analytics dashboard
│   └── analytics.js              # Analytics logic
├── server.js                     # Express + MQTT + Socket.IO backend
├── resq.db                       # SQLite database
├── state.json                    # Persisted runtime state
├── package.json
└── package-lock.json

