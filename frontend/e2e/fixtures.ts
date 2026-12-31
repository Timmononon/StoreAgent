import { test as base } from '@playwright/test';
export { expect, type Page } from '@playwright/test';

// A signed-in shell fetches the badge before any page is opened. Keep that
// request in the browser fixture instead of sending it to a local backend.
export const test = base.extend({
  page: async ({ page }, use) => {
    await page.route('**/v1/me/notifications?size=1', (route) =>
      route.fulfill({ json: { enabled: false, unread: 0, items: [], next_cursor: null } })
    );
    await use(page);
  },
});
