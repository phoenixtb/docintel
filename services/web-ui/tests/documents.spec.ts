import { storedDocument } from './support/fakeApi';
import { expect, expectNoA11yViolations, test, userWithRole } from './support/fixtures';

const HANDBOOK = new URL('./fixtures/handbook.txt', import.meta.url).pathname;

test.describe('Documents', () => {
  test('lists the tenant\'s uploaded documents with their status', async ({ page, api, signIn }) => {
    api.documents = [
      storedDocument({ id: 'doc-1', filename: 'leave-policy.pdf', status: 'COMPLETED', metadata: { source: 'upload' } }),
      storedDocument({ id: 'doc-2', filename: 'broken-scan.pdf', status: 'FAILED', metadata: { source: 'upload' } }),
    ];
    await signIn('/documents');

    const completed = page.getByRole('row', { name: /leave-policy\.pdf/ });
    await expect(completed).toBeVisible();
    await expect(completed).toContainText('COMPLETED');
    const failed = page.getByRole('row', { name: /broken-scan\.pdf/ });
    await expect(failed).toBeVisible();
    await expect(failed).toContainText('FAILED');
  });

  test('shows an empty state when the tenant has no documents', async ({ page, signIn }) => {
    await signIn('/documents');

    await expect(page.getByText('No uploaded documents yet.')).toBeVisible();
    await expect(page.getByText('Upload a document above to get started.')).toBeVisible();
  });

  test('keeps the Upload button disabled until a file is chosen', async ({ page, signIn }) => {
    await signIn('/documents');
    const upload = page.getByRole('button', { name: 'Upload', exact: true });
    await expect(upload).toBeDisabled();

    await page.getByLabel('Document file to upload').setInputFiles(HANDBOOK);

    await expect(upload).toBeEnabled();
  });

  test('offers text, Markdown, PDF, Word, PowerPoint and Excel files', async ({ page, signIn }) => {
    await signIn('/documents');
    await expect(page.getByLabel('Document file to upload')).toHaveAttribute(
      'accept',
      '.txt,.pdf,.docx,.md,.pptx,.xlsx'
    );
  });

  test('uploads the chosen file with the selected domain', async ({ page, api, signIn }) => {
    await signIn('/documents');

    await page.getByRole('radio', { name: 'HR Policy' }).check();
    await page.getByLabel('Document file to upload').setInputFiles(HANDBOOK);
    await page.getByRole('button', { name: 'Upload', exact: true }).click();

    await expect(page.getByText('Uploaded "handbook.txt" successfully')).toBeVisible();
    const uploads = api.requestsTo('POST', '/api/v1/documents');
    expect(uploads).toHaveLength(1);
    expect(uploads[0].body).toContain('filename="handbook.txt"');
    expect(uploads[0].body).toMatch(/name="domain"\r\n\r\nhr_policy\r\n/);
  });

  test('sends no access list for the default choice', async ({ page, api, signIn }) => {
    await signIn('/documents');

    await page.getByLabel('Document file to upload').setInputFiles(HANDBOOK);
    await page.getByRole('button', { name: 'Upload', exact: true }).click();

    await expect(page.getByText('Uploaded "handbook.txt" successfully')).toBeVisible();
    expect(api.requestsTo('POST', '/api/v1/documents')[0].body).not.toContain('name="acl"');
  });

  test('offers a tenant user no classification above internal and no admins-only choice', async ({ page, signIn }) => {
    await signIn('/documents');

    await expect(page.getByLabel('Classification').getByRole('option')).toHaveText(['Public', 'Internal']);
    await expect(page.getByLabel('Classification')).toHaveValue('internal');
    await expect(page.getByRole('checkbox', { name: 'Admins only' })).toHaveCount(0);
  });

  test('offers a tenant user no reprocessing', async ({ page, api, signIn }) => {
    api.documents = [storedDocument({ status: 'FAILED', metadata: { source: 'upload' } })];
    await signIn('/documents');

    await expect(page.getByRole('row', { name: /leave-policy\.pdf/ })).toBeVisible();
    await expect(page.getByRole('button', { name: /^Reprocess/ })).toHaveCount(0);
  });

  test.describe('as a tenant admin', () => {
    test.use({ user: userWithRole('tenant_admin') });

    test('reprocesses a document with the domain its upload was given', async ({ page, api, signIn }) => {
      api.documents = [
        storedDocument({ id: 'doc-1', filename: 'broken-scan.pdf', status: 'FAILED', metadata: { source: 'upload', domain_hint: 'hr_policy' } }),
      ];
      api.on('POST', '/api/v1/documents/doc-1/reprocess', () => {
        api.documents = [{ ...api.documents[0], status: 'PENDING' }];
        return { json: { documentId: 'doc-1', status: 'PENDING', message: 'queued' } };
      });
      await signIn('/documents');

      await page.getByRole('button', { name: 'Reprocess broken-scan.pdf' }).click();

      await expect(page.getByText('Reprocessing "broken-scan.pdf"')).toBeVisible();
      const calls = api.requests.filter((r) => r.method === 'POST' && r.path === '/api/v1/documents/doc-1/reprocess');
      expect(calls).toHaveLength(1);
      expect(calls[0].query).toBe('?domain=hr_policy');
      await expect(page.getByRole('row', { name: /broken-scan\.pdf/ })).toContainText('PENDING');
      await expect(page.getByRole('button', { name: 'Reprocess broken-scan.pdf' })).toHaveCount(0);
    });

    test('reprocesses a sample document with the domain of its dataset', async ({ page, api, signIn }) => {
      api.documents = [
        storedDocument({ id: 'doc-1', filename: 'techqa_0001.txt', status: 'COMPLETED', metadata: { source: 'sample_dataset', domain: 'technical' } }),
      ];
      api.on('POST', '/api/v1/documents/doc-1/reprocess', () => ({ json: { documentId: 'doc-1', status: 'PENDING' } }));
      await signIn('/documents');

      await page.getByRole('button', { name: 'Reprocess techqa_0001.txt' }).click();

      await expect(page.getByText('Reprocessing "techqa_0001.txt"')).toBeVisible();
      expect(api.requestsTo('POST', '/api/v1/documents/doc-1/reprocess')[0].query).toBe('?domain=technical');
    });

    test('reprocesses an upload that was given no domain without one', async ({ page, api, signIn }) => {
      api.documents = [storedDocument({ id: 'doc-1', filename: 'notes.txt', status: 'COMPLETED', metadata: { source: 'upload' } })];
      api.on('POST', '/api/v1/documents/doc-1/reprocess', () => ({ json: { documentId: 'doc-1', status: 'PENDING' } }));
      await signIn('/documents');

      await page.getByRole('button', { name: 'Reprocess notes.txt' }).click();

      await expect(page.getByText('Reprocessing "notes.txt"')).toBeVisible();
      expect(api.requestsTo('POST', '/api/v1/documents/doc-1/reprocess')[0].query).toBe('');
    });

    test('offers no reprocessing of a document that is still being ingested', async ({ page, api, signIn }) => {
      api.documents = [
        storedDocument({ id: 'doc-1', filename: 'done.pdf', status: 'COMPLETED' }),
        storedDocument({ id: 'doc-2', filename: 'busy.pdf', status: 'PROCESSING' }),
      ];
      await signIn('/documents');

      await expect(page.getByRole('button', { name: 'Reprocess done.pdf' })).toBeVisible();
      await expect(page.getByRole('button', { name: 'Reprocess busy.pdf' })).toHaveCount(0);
    });

    test('shows the reason the server gives for a refused reprocess, or its status without one', async ({ page, api, signIn }) => {
      api.documents = [
        storedDocument({ id: 'doc-1', filename: 'gone.pdf', status: 'COMPLETED' }),
        storedDocument({ id: 'doc-2', filename: 'odd.pdf', status: 'COMPLETED' }),
      ];
      api.on('POST', '/api/v1/documents/doc-1/reprocess', () => ({
        status: 404,
        json: { code: 'DOCUMENT_NOT_FOUND', detail: 'Document not found.' },
      }));
      api.on('POST', '/api/v1/documents/doc-2/reprocess', () => ({ status: 502, json: {} }));
      await signIn('/documents');

      await page.getByRole('button', { name: 'Reprocess gone.pdf' }).click();
      await expect(page.getByText('Reprocess failed: Document not found.').first()).toBeVisible();

      await page.getByRole('button', { name: 'Reprocess odd.pdf' }).click();
      await expect(page.getByText('Reprocess failed: HTTP 502').first()).toBeVisible();
    });

    test('uploads with the chosen classification and admins-only list', async ({ page, api, signIn }) => {
      await signIn('/documents');

      await expect(page.getByLabel('Classification').getByRole('option')).toHaveText([
        'Public',
        'Internal',
        'Confidential',
      ]);
      await page.getByLabel('Classification').selectOption('confidential');
      await page.getByRole('checkbox', { name: 'Admins only' }).check();
      await page.getByLabel('Document file to upload').setInputFiles(HANDBOOK);
      await page.getByRole('button', { name: 'Upload', exact: true }).click();

      await expect(page.getByText('Uploaded "handbook.txt" successfully')).toBeVisible();
      const body = api.requestsTo('POST', '/api/v1/documents')[0].body ?? '';
      const acl = JSON.parse(/name="acl"\r\n\r\n(.*)\r\n/.exec(body)![1]);
      expect(acl).toEqual({
        classification: 'confidential',
        allowedRoles: ['platform_admin', 'tenant_admin'],
        allowedUsers: [],
      });
      // The form goes back to the default for the next upload.
      await expect(page.getByLabel('Classification')).toHaveValue('internal');
      await expect(page.getByRole('checkbox', { name: 'Admins only' })).not.toBeChecked();
    });

    test('shows the reason the server gives for a refused upload', async ({ page, api, signIn }) => {
      api.on('POST', '/api/v1/documents', () => ({
        status: 409,
        json: { code: 'ACL_CONFLICT', detail: 'This content is already stored with another access list.' },
      }));
      await signIn('/documents');

      await page.getByLabel('Document file to upload').setInputFiles(HANDBOOK);
      await page.getByRole('button', { name: 'Upload', exact: true }).click();

      await expect(
        page.getByText('Upload failed: This content is already stored with another access list.')
      ).toBeVisible();
    });
  });

  test('marks a document that is not internal and open', async ({ page, api, signIn }) => {
    api.documents = [
      storedDocument({
        id: 'doc-1',
        filename: 'board-minutes.pdf',
        metadata: { source: 'upload' },
        acl: { classification: 'confidential', allowedRoles: ['platform_admin', 'tenant_admin'], allowedUsers: [] },
      }),
      storedDocument({
        id: 'doc-2',
        filename: 'handbook.pdf',
        metadata: { source: 'upload' },
        acl: { classification: 'internal', allowedRoles: [], allowedUsers: [] },
      }),
    ];
    await signIn('/documents');

    await expect(page.getByRole('row', { name: /board-minutes\.pdf/ })).toContainText('Confidential · Admins only');
    const open = page.getByRole('row', { name: /handbook\.pdf/ });
    await expect(open).toBeVisible();
    await expect(open).not.toContainText('Internal');
  });

  test('shows an error when the upload fails', async ({ page, api, signIn }) => {
    api.on('POST', '/api/v1/documents', () => ({ status: 500, json: { code: 'INTERNAL' } }));
    await signIn('/documents');

    await page.getByLabel('Document file to upload').setInputFiles(HANDBOOK);
    await page.getByRole('button', { name: 'Upload', exact: true }).click();

    await expect(page.getByText('Upload failed: HTTP 500')).toBeVisible();
    await expect(page.getByText('Uploaded "handbook.txt" successfully')).toHaveCount(0);
  });

  test('shows the indexed vector count from vector-stats', async ({ page, signIn }) => {
    await signIn('/documents');

    await expect(page.getByText('Total Chunks')).toBeVisible();
    await expect(page.getByText('HR Policy', { exact: true }).first()).toBeVisible();
    // total_vectors and the hr_policy tenant stat are both 120
    await expect(page.getByText('120', { exact: true })).toHaveCount(2);
    await expect(page.getByText('No documents indexed yet.')).toHaveCount(0);
  });

  test('has no WCAG 2.1 AA violations on the documents page', async ({ page, api, signIn }) => {
    api.documents = [storedDocument({ filename: 'leave-policy.pdf', metadata: { source: 'upload' } })];
    await signIn('/documents');
    await expect(page.getByRole('row', { name: /leave-policy\.pdf/ })).toBeVisible();
    await expect(page.getByText('Total Chunks')).toBeVisible();

    await expectNoA11yViolations(page);
  });
});

test.describe('Landing page', () => {
  test('has no WCAG 2.1 AA violations when signed out', async ({ page }) => {
    await page.goto('/');
    await expect(page.getByRole('button', { name: 'Sign In' })).toBeVisible();

    await expectNoA11yViolations(page);
  });
});
