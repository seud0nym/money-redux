import { queryOptions } from '@tanstack/react-query';
import { api } from './client';

export const healthQuery = queryOptions({
  queryKey: ['health'],
  queryFn: async () => {
    const { data, error } = await api.GET('/api/health');
    if (error || !data) throw new Error('health');
    return data;
  },
});
