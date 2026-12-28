# Appointments starter

Bookings for a hair and beauty salon: clients, services, stylists and appointments. A small clinic can
rename Stylist to Practitioner and Service to Procedure. Three roles besides the administrator:
Manager, Receptionist and Stylist. A Receptionist books and changes visits and keeps the client list, but
cannot delete anything or change the services and their prices; a Stylist only reads, and updates visits.

```sh
npdev init my-salon --from starter-appointments
cd my-salon
npdev dev --model model.json
```

Open http://localhost:8080 and sign in as `admin` with the password in
`my-salon-app/secrets/FIRST_ADMIN.txt` (the app writes that file the first time it starts). Change the
password from the menu when you can.

## Add a second person

In the menu under your name open **Users**, then **Invite a person**: type their e-mail address, pick a role
(Manager, Receptionist or Stylist) and press **Send invitation**. With no mail server set up, no e-mail is
sent: the screen shows a link that works once, so pass it on yourself. They choose a password and sign in
with their e-mail address.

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
