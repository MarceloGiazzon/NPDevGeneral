# Field-service starter

Work orders for a business that sends people out to fix things: customers, technicians, jobs and the
parts used on each job. Two roles besides the administrator: Dispatcher and Technician.

```sh
npdev init my-jobs --from starter-field-service
cd my-jobs
npdev dev --model model.json
```

Open http://localhost:8080 and paste the API key the first boot prints.

## What to try first

1. Read the home dashboard: open jobs, urgent jobs, jobs by status and by priority.
2. Open **Jobs** and edit "Replace flickering reading-room lights" (the pencil). Set **Status** to
   Scheduled and press **Save**. It is refused, because a scheduled job needs a technician and a time.
   Fill both in and save again.
3. Move a job on the same way: In progress, then Done. The app refuses to skip a step, and a finished
   job cannot be reopened.
4. Open **Parts used** and add a part to a job. The line total and the job's parts total are worked out
   for you.
5. Open **Customers**: each one shows how many jobs they have.

## Change it

`model.json` is the whole app, short enough to read in one go. Add a field to `WorkOrder` (for example
`"photo"` with type `file`) and save: `npdev dev` rebuilds the app and keeps your data.
