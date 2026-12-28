# Small-shop starter

Orders and stock for a coffee and tea shop: products, customers, orders with their lines, and the stock
movements that add up to what is in stock. Two roles besides the administrator: Manager and Clerk. A Clerk
takes orders, keeps customers and records stock movements, but cannot delete anything or change a product or
its price.

```sh
npdev init my-shop --from starter-shop
cd my-shop
npdev dev --model model.json
```

Open http://localhost:8080 and sign in as `admin` with the password in `my-shop-app/secrets/FIRST_ADMIN.txt`
(the app writes that file the first time it starts). Change the password from the menu when you can.

## Add a second person

In the menu under your name open **Users**, then **Invite a person**: type their e-mail address, pick a role
(Manager or Clerk) and press **Send invitation**. With no mail server set up, no e-mail is sent: the screen
shows a link that works once, so pass it on yourself. They choose a password and sign in with their e-mail
address.

## What to try first

1. Read the home dashboard: orders still to send, products running low, orders by status and stock by
   category.
2. Open **Orders** and edit A-1003 (the pencil). Set **Status** to Shipped and press **Save**.
3. Open **Products** and press **Refresh**: Peppermint tea went from 5 to 2 and Earl Grey from 20
   to 18.
4. Orders go New, Packed, Shipped. Try to set a New order straight to Shipped: the app refuses.
5. Create an order, then open **Order lines** and add a line to it. The line total and the order total
   are worked out for you.

When a delivery arrives, open **Stock movements** and add one: the product, the number that came in and
the reason Delivery. **In stock** is the sum of a product's movements; you do not type it.

## Change it

`model.json` is the whole app, short enough to read in one go. The stock rule is the rollup on `Product`
plus the flow `TakeStockWhenShipped`: it runs when the event `OrderShipped` fires and records one Sale
movement for each line. Change the products to your own and save: `npdev dev` rebuilds the app and keeps
your data.

Shipping does not stop you from selling more than you have: stock can go below zero.
