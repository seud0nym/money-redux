-- V10: leave investment cash out of the forecast (docs/schema-design.md, section 3.2; issue #455). Until V10 the import
-- put every bank, cash and credit card account in the forecast, the cash accounts of investment accounts included:
-- Money stores those as ordinary bank accounts. From V10 a new one starts at 0. This sets the ones a book already has,
-- once; after that the setting is the user's.
--
-- Which accounts: a bank or cash account linked to an investment account, whichever of the two names the other
-- (Holdings.linkedCash in the server).
--
-- The stamp moves by one instead of to the time of the migration (which account_updated would give it): the row's
-- version has to change, so an editor still open on the old value is refused, but a re-import must not take the row
-- for one edited in the app since the last import (D15).

UPDATE account
  SET include_in_forecast = 0, updated_at_ms = updated_at_ms + 1
  WHERE include_in_forecast = 1
    AND kind IN ('bank', 'cash')
    AND EXISTS (SELECT 1 FROM account i
      WHERE i.kind = 'investment' AND (i.id = account.related_account_id OR i.related_account_id = account.id));
