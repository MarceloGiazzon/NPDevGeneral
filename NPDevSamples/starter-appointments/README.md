# Appointments starter

Bookings for a hair and beauty salon: clients, services, stylists and appointments. A small clinic can
rename Stylist to Practitioner and Service to Procedure. Three roles besides the administrator:
Manager, Receptionist and Stylist.

```sh
npdev init my-salon --from starter-appointments
cd my-salon
npdev dev --model model.json
```

Open http://localhost:8080 and paste the API key the first boot prints.

## What to try first

1. Read the home dashboard: upcoming visits, money taken, visits by status, by booking channel and by day.
2. Open **Appointments**, edit a booked one (the pencil), set **Status** to Confirmed and press **Save**.
3. Set a confirmed one to Completed without a price. It is refused; fill in **Price charged** and save
   again.
4. Book a second client with the same stylist at exactly the same time as an existing visit. It is
   refused.
5. Open **Clients**: each one shows how many bookings they have.

## Change it

`model.json` is the whole app, short enough to read in one go. Change the services and stylists to your
own, or add a field (for example `"birthday"` with type `date` on `Client`) and save: `npdev dev`
rebuilds the app and keeps your data.

The demo visits have fixed dates around the new year of 2027, so move them if you want the diary to look
current.
